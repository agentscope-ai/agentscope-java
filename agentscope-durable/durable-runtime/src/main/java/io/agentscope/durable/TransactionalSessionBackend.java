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
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableMessages.ToolResponse;
import io.agentscope.durable.DurableTypes.ActiveTurnCancellation;
import io.agentscope.durable.DurableTypes.AppliedResult;
import io.agentscope.durable.DurableTypes.BackgroundCompletion;
import io.agentscope.durable.DurableTypes.BlockerKind;
import io.agentscope.durable.DurableTypes.CancelTarget;
import io.agentscope.durable.DurableTypes.CheckpointCandidate;
import io.agentscope.durable.DurableTypes.CheckpointEligibility;
import io.agentscope.durable.DurableTypes.CheckpointMetadata;
import io.agentscope.durable.DurableTypes.CheckpointView;
import io.agentscope.durable.DurableTypes.CommandReceipt;
import io.agentscope.durable.DurableTypes.Commit;
import io.agentscope.durable.DurableTypes.CommitReceipt;
import io.agentscope.durable.DurableTypes.ControlCommand;
import io.agentscope.durable.DurableTypes.ControlKind;
import io.agentscope.durable.DurableTypes.DelegationLink;
import io.agentscope.durable.DurableTypes.DelegationParent;
import io.agentscope.durable.DurableTypes.DelegationPolicy;
import io.agentscope.durable.DurableTypes.DelegationTarget;
import io.agentscope.durable.DurableTypes.DelegationView;
import io.agentscope.durable.DurableTypes.EventInput;
import io.agentscope.durable.DurableTypes.EventPage;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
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
import io.agentscope.durable.DurableTypes.Lifecycle;
import io.agentscope.durable.DurableTypes.ModelCallPage;
import io.agentscope.durable.DurableTypes.ModelCallView;
import io.agentscope.durable.DurableTypes.PublicEvent;
import io.agentscope.durable.DurableTypes.RecoveryPolicy;
import io.agentscope.durable.DurableTypes.RecoveryView;
import io.agentscope.durable.DurableTypes.RemoteJobProgress;
import io.agentscope.durable.DurableTypes.Restoration;
import io.agentscope.durable.DurableTypes.RunPage;
import io.agentscope.durable.DurableTypes.RunStepRef;
import io.agentscope.durable.DurableTypes.RunView;
import io.agentscope.durable.DurableTypes.SessionActivity;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.SessionPage;
import io.agentscope.durable.DurableTypes.SessionPhase;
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
import io.agentscope.durable.DurableTypes.ToolCall;
import io.agentscope.durable.DurableTypes.ToolExecution;
import io.agentscope.durable.DurableTypes.ToolExecutionStatus;
import io.agentscope.durable.DurableTypes.ToolExecutionView;
import io.agentscope.durable.DurableTypes.ToolPhase;
import io.agentscope.durable.DurableTypes.TurnBlocker;
import io.agentscope.durable.DurableTypes.TurnInputs;
import io.agentscope.durable.DurableTypes.TurnPage;
import io.agentscope.durable.DurableTypes.TurnProgress;
import io.agentscope.durable.DurableTypes.TurnReceipt;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.TurnView;
import io.agentscope.durable.DurableTypes.VerificationView;
import io.agentscope.durable.DurableTypes.WaitCondition;
import io.agentscope.durable.store.ObjectStore;
import io.agentscope.durable.store.ObjectStore.Reference;
import io.agentscope.durable.store.RecordObjectStore;
import io.agentscope.durable.store.RecordStore;
import io.agentscope.durable.store.TransactionMap;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import jdk.jfr.Enabled;
import jdk.jfr.EventType;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/**
 * Shared admission/ownership/commit state machine. SQL and remote access do not duplicate it.
 * Each Thread owns its active Turn, journal, checkpoints and events in one storage scope.
 */
public final class TransactionalSessionBackend implements SessionBackend {
    @Name("io.agentscope.DurableExecutionResultCommit")
    @Enabled(false)
    @StackTrace(false)
    private static final class ExecutionResultCommitEvent extends jdk.jfr.Event {
        private static final EventType TYPE =
                EventType.getEventType(ExecutionResultCommitEvent.class);

        String executionId;
        String turnId;
        long sequence;
    }

    private static final String DISPATCH_QUEUE = "turn-dispatch";
    private static final int STATE_FORMAT = 30;
    private static final int BACKGROUND_SUMMARY_LIMIT = 1024;
    private final RecordStore store;
    private final ObjectStore objects;
    private static final CommitPolicy NO_POLICY = (tx, definition, lease, commit) -> {};
    private final CommitPolicy policy;

    /** Thread-scoped policy for model/tool admission and terminal commits. No network I/O. */
    @FunctionalInterface
    public interface CommitPolicy {
        void check(
                RecordStore.Transaction transaction,
                ThreadSpec definition,
                Lease lease,
                Commit commit);
    }

    /** Requests one prerequisite refresh after rollback and then revalidates the original commit. */
    public static final class CommitPrerequisite extends RuntimeException {
        private final Runnable refresh;

        public CommitPrerequisite(Runnable refresh) {
            this.refresh = Objects.requireNonNull(refresh);
        }
    }

    public TransactionalSessionBackend(RecordStore store) {
        this(store, new RecordObjectStore(store));
    }

    public TransactionalSessionBackend(RecordStore store, ObjectStore objects) {
        this(store, objects, NO_POLICY);
    }

    public TransactionalSessionBackend(
            RecordStore store, ObjectStore objects, CommitPolicy policy) {
        this.store = Objects.requireNonNull(store);
        this.objects = Objects.requireNonNull(objects);
        this.policy = Objects.requireNonNull(policy);
    }

    public record StoredContent(JsonNode inline, Reference reference) {}

    @Override
    public Optional<LocalStorage> localStorage() {
        return Optional.of(new LocalStorage(store, objects));
    }

    private JsonNode storeContent(SessionKey session, JsonNode value) {
        return storeContent(session, value, false);
    }

    private JsonNode storeContent(SessionKey session, JsonNode value, boolean journalEntry) {
        return storeContent(session, value, externalContentBytes(value, journalEntry));
    }

    private byte[] externalContentBytes(JsonNode value, boolean journalEntry) {
        byte[] bytes = DurableJson.value(value).toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > ObjectStore.MAX_BYTES)
            throw error(DurableException.Code.INVALID, "Stored content exceeds object limit");
        // Database-backed content is already protected by the owning Thread transaction.
        return !(objects instanceof RecordObjectStore)
                        && (bytes.length > 16384
                                || journalEntry && externallyStoredHandoffChunk(value))
                ? bytes
                : null;
    }

    private JsonNode storeContent(SessionKey session, JsonNode value, byte[] externalBytes) {
        return externalBytes == null
                ? DurableJson.value(new StoredContent(DurableJson.copy(value), null))
                : DurableJson.value(
                        new StoredContent(null, objects.put(objectScope(session), externalBytes)));
    }

    private boolean externallyStoredHandoffChunk(JsonNode value) {
        if (value == null || !"model/chunk".equals(value.path("type").asText())) return false;
        var payload = value.path("payloadJson");
        return payload.isTextual()
                && DurableJson.parse(payload.textValue()).path("modelHandoff").booleanValue();
    }

    private JsonNode readContent(SessionKey session, JsonNode stored) {
        if (stored == null || stored.isNull()) return DurableJson.value(null);
        var value = DurableJson.convert(stored, StoredContent.class);
        return value.reference() == null
                ? DurableJson.copy(value.inline())
                : DurableJson.parse(
                        new String(readObject(session, value.reference()), StandardCharsets.UTF_8));
    }

    private static String objectScope(SessionKey key) {
        return DurableJson.hash(key);
    }

    @Override
    public Reference putObject(SessionKey session, byte[] bytes) {
        change(session, (s, n) -> null);
        return objects.put(objectScope(session), bytes);
    }

    @Override
    public byte[] readObject(SessionKey session, Reference reference) {
        if (!objectScope(session).equals(reference.scope()))
            throw error(DurableException.Code.INVALID, "Object belongs to another session");
        return objects.read(reference);
    }

    /** Closes the supplied record store; resource ownership is defined by its implementation. */
    @Override
    public void close() {
        store.close();
    }

    @Override
    public Capabilities capabilities() {
        var c = store.capabilities();
        return new Capabilities(
                "durable.v1",
                c.implementation(),
                c.durable(),
                c.sharedAcrossHosts(),
                true,
                true,
                true,
                true,
                false);
    }

    public static final class State {
        public int format = STATE_FORMAT;
        public SessionView session;
        public String creationDigest;
        public ThreadData execution;
        public long admitted;
        public long sequence;
        public long retainedAfter;
        public SessionActivity activity = new SessionActivity(SessionPhase.IDLE, List.of());
        @JsonIgnore public boolean activityChanged;
        @JsonIgnore public boolean scheduleUnchanged;
        @JsonIgnore public long handoffPublicationGrace;
        @JsonIgnore public boolean firstHandoffPublication;
        @JsonIgnore public boolean retriesExhausted;
        @JsonIgnore public RecordStore.Transaction tx;
        @JsonIgnore public RecordStore.Transaction threadTx;
        @JsonIgnore public ThreadData thread;
        @JsonIgnore public State catalogue;
        @JsonIgnore public ThreadResultDelivery delivery;
        @JsonIgnore public TurnDispatch.Reason dispatchReason = TurnDispatch.Reason.RECOVERY;
        @JsonIgnore public Map<String, ThreadData> threads;
        @JsonIgnore public List<TransactionMap<?>> details = new ArrayList<>();
        @JsonIgnore public TransactionMap<TurnData> turns;
        @JsonIgnore public Map<String, Admission> admissions;
        @JsonIgnore public Map<String, String> commands;
        @JsonIgnore public TransactionMap<String> executions;
        @JsonIgnore public TransactionMap<JsonNode> messages;
        @JsonIgnore public TransactionMap<JsonNode> projectedTools;
        @JsonIgnore public TransactionMap<JsonNode> artifacts;
        @JsonIgnore public TransactionMap<JsonNode> interactions;
        @JsonIgnore public TransactionMap<JsonNode> projectedSignals;
        @JsonIgnore public Map<String, String> eventDigests;
    }

    public static final class ThreadData {
        public ThreadSpec definition;
        public boolean sessionClosed;
        public Lifecycle status = Lifecycle.OPEN;
        public long admitted;
        public long settled;

        /** Delivery IDs stay here until committed in a parent's native checkpoint. */
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        public Map<String, Boolean> backgroundInputs = new LinkedHashMap<>();

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        public Set<String> retriedBackgroundInputs = new LinkedHashSet<>();

        public String jobLatestTurnId;

        @JsonInclude(JsonInclude.Include.NON_NULL)
        public DelegationPolicy delegationPolicy;

        public TurnData head;
        public CheckpointMetadata checkpointMetadata;
        public long checkpointPosition;
        public long checkpointResourcePosition;
        public long checkpointJournalAnchor;
        public long journalPosition;
        public String journalCommitId;
        public long replayAfter;
        public long resourcePosition;
        public String journalBranch = "initial";
        public long epoch;
        public long dispatchGeneration;
        public long dispatchReadyAt = -1;
        public long dispatchLeaseEpoch;
        public Long dispatchEligibleAt;
        public long dispatchPublicationAt;
        public TurnDispatch dispatch;

        public ThreadView view() {
            return new ThreadView(definition, status);
        }
    }

    public record Admission(String digest, TurnReceipt receipt) {}

    public static final class TurnData {
        public String id;
        public String threadId;
        public String lastRunId;
        public SessionResources.Version invocationWorkspaceVersion;
        public DelegationParent parent;
        public RemoteJobProgress remoteJobProgress;
        public long invocationCount;
        public String inputRequestId;
        public boolean backgroundWakeup;

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        public List<String> wakeupInputs = List.of();

        public long inputRevision;
        public TurnStatus status = TurnStatus.QUEUED;
        public long revision;
        public long pauseRevision;
        public String owner;
        public long epoch;
        public long expiresAt;
        public long nextAttemptAt;
        public boolean cancel;
        public JsonNode output;
        public String error;
        public WaitCondition waiting;
        public DurableTypes.RecoveryPolicy claimPolicy;

        @JsonInclude(JsonInclude.Include.NON_NULL)
        public HarnessAdapter.Features features;

        public RecoveryView recovery;
        public long failedEpoch;
        public int consecutiveLostRuns;
        public boolean jobWaitRegistered;
        public boolean eventDrivenTools;

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        public boolean hasToolPhases;

        public boolean hasTools;

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        public boolean toolProjectionsIndexed;

        public int pendingToolResults;
        public int unappliedToolResults;
        public Set<String> pendingInputs = new LinkedHashSet<>();
        public Set<String> activeCancellationRequests = new LinkedHashSet<>();
        public Set<String> pendingInteractions = new LinkedHashSet<>();
        @JsonIgnore public Map<String, ToolData> tools = new LinkedHashMap<>();
        @JsonIgnore public Map<String, Signal> signals = new LinkedHashMap<>();
        @JsonIgnore public Map<String, VerificationView> verifications = new LinkedHashMap<>();
        public List<String> consumed = new ArrayList<>();
        public List<String> withdrawn = new ArrayList<>();
        @JsonIgnore public Map<String, CommitReceipt> receipts = new LinkedHashMap<>();
    }

    public static final class ToolData {
        public ExecutionRequest request;
        public boolean attempted;
        public boolean eventDriven;

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        public boolean cancellationStaged;

        public Executor.Capabilities executorCapabilities;
        public long resultRevision;
        public long sourceSequence;
        public ExecutionResult result =
                new ExecutionResult(ExecutionState.PENDING, null, null, null);
        public boolean applied;
        public RunStepRef appliedAt;
        public DelegationData delegation;
        public JobWait jobWait;

        public ToolExecution view() {
            return new ToolExecution(
                    request,
                    attempted,
                    result,
                    applied,
                    appliedAt,
                    delegation == null ? null : delegation.child);
        }
    }

    public static final class DelegationData {
        public DelegationTarget target;
        public DelegationLink child;
        public boolean cancelRequested;

        DelegationView view(ExecutionRequest parent) {
            return new DelegationView(parent, child, cancelRequested);
        }
    }

    public record JobWait(
            String jobId, String childTurnId, long deadline, ExecutionResult outcome) {}

    private record RecordedJobCommand(String digest, JobCommandReceipt receipt) {}

    private static String positionKey(long value) {
        return String.format(Locale.ROOT, "%020d", value);
    }

    private static State load(RecordStore.Transaction tx) {
        State state = decode(tx.get(""));
        if (state == null) throw error(DurableException.Code.NOT_FOUND, "Durable scope not found");
        return attach(state, tx);
    }

    static boolean modelTurnActive(RecordStore.Transaction tx, ModelExecutions.Key key) {
        var state = load(tx);
        requireThread(state, key.thread());
        var turn = requireTurn(state, key.turnId());
        return !turn.cancel && !turn.status.terminal();
    }

    /** Commit readiness in the same transaction as the completed result. */
    static void modelOutputReady(RecordStore.Transaction tx, ModelExecutions.Key key) {
        var state = load(tx);
        requireThread(state, key.thread());
        var turn = requireTurn(state, key.turnId());
        String wakeKey = key.wakeKey();
        acceptSignal(state, turn, new Signal(wakeKey, wakeKey, DurableJson.value(true)));
        save(state);
    }

    private static State attach(State state, RecordStore.Transaction tx) {
        state.tx = tx;
        if (state.execution != null) {
            state.thread = state.execution;
            state.threadTx = threadTransaction(tx, state.thread.definition.key());
        }
        state.threads = new TransactionMap<>(tx, "thread:", ThreadData.class);
        state.turns = new TransactionMap<>(tx, "turn:", TurnData.class);
        state.admissions = new TransactionMap<>(tx, "admission:", Admission.class);
        state.commands = new TransactionMap<>(tx, "command:", String.class);
        state.eventDigests = new TransactionMap<>(tx, "event-id:", String.class);
        state.executions = new TransactionMap<>(tx, "execution:", String.class);
        state.messages = new TransactionMap<>(tx, "message:", JsonNode.class);
        state.projectedTools = new TransactionMap<>(tx, "tool-view:", JsonNode.class);
        state.artifacts = new TransactionMap<>(tx, "artifact:", JsonNode.class);
        state.interactions = new TransactionMap<>(tx, "interaction-view:", JsonNode.class);
        state.projectedSignals = new TransactionMap<>(tx, "signal-view:", JsonNode.class);
        return state;
    }

    private static TurnData current(State state) {
        var thread = state.thread;
        while (thread.settled < thread.admitted) {
            if (thread.head == null) {
                var id = state.threadTx.get("queue:" + positionKey(thread.settled + 1));
                var queued = lookupTurn(state, id.asText());
                if (queued == null)
                    throw error(DurableException.Code.NOT_FOUND, "Queued Turn not found");
                state.turns.remove(queued.id);
                thread.head = queued;
            }
            var turn = thread.head;
            if (!turn.status.terminal()) return requireTurn(state, turn.id);
            state.turns.write(turn.id, turn);
            thread.head = null;
            thread.settled++;
        }
        return null;
    }

    private static long readyAt(TurnData turn, long now) {
        if (turn == null) return -1;
        if (turn.status == TurnStatus.PAUSED) return -1;
        if (turn.owner != null && turn.expiresAt > now) return turn.expiresAt;
        boolean waitingForNativeEvidence = awaitingNativeToolReconciliation(turn);
        if (waitingForNativeEvidence
                && !waitSatisfied(turn, turn.waiting, now)
                && turn.tools.values().stream().allMatch(tool -> tool.result.state().terminal()))
            return -1;
        long ready = Math.max(turn.nextAttemptAt, turn.expiresAt);
        if (turn.status == TurnStatus.PAUSING) return ready;
        if (turn.cancel || turn.recovery != null && !turn.recovery.retryAllowed()) {
            // A control must reach every outstanding operation before the Turn can park.
            // Direct providers still need observation. The last terminal event wakes settlement.
            if (turn.pendingToolResults == 0 || !turn.eventDrivenTools) return ready;
            for (var tool : turn.tools.values()) {
                if (tool.result.state().terminal()) continue;
                if (!tool.cancellationStaged) return ready;
            }
            return -1;
        }
        if (turn.recovery != null) {
            ready = Math.max(ready, turn.recovery.retryAt());
        }
        if (!turn.cancel
                && turn.status != TurnStatus.PAUSING
                && turn.waiting != null
                && !waitingForNativeEvidence
                && turn.signals.values().stream()
                        .noneMatch(
                                v ->
                                        !turn.consumed.contains(v.id())
                                                && !turn.withdrawn.contains(v.id())
                                                && turn.waiting.matches(v.key()))) {
            return turn.waiting.deadline() == 0 ? -1 : Math.max(ready, turn.waiting.deadline());
        }
        if (turn.eventDrivenTools || turn.jobWaitRegistered) {
            boolean hasEventDriven = false;
            long nextJobDeadline = Long.MAX_VALUE;
            for (var tool : turn.tools.values()) {
                if (tool.result.state().terminal()) continue;
                if (tool.jobWait != null) {
                    if (tool.jobWait.outcome() != null) return ready;
                    nextJobDeadline = Math.min(nextJobDeadline, tool.jobWait.deadline());
                } else if (tool.eventDriven) {
                    hasEventDriven = true;
                } else {
                    return ready;
                }
            }
            if (nextJobDeadline != Long.MAX_VALUE) return Math.max(ready, nextJobDeadline);
            if (hasEventDriven) return -1;
        }
        return ready;
    }

    private <T> T change(SessionKey key, BiFunction<State, Long, T> action) {
        return withState(key, action, true);
    }

    private <T> T inspect(SessionKey key, BiFunction<State, Long, T> action) {
        return withState(key, action, false);
    }

    private <T> T inspect(ThreadKey key, BiFunction<State, Long, T> action) {
        return store.snapshot(key.storageKey(), tx -> action.apply(threadState(tx, key), tx.now()));
    }

    private <T> T withState(SessionKey key, BiFunction<State, Long, T> action, boolean persist) {
        Function<RecordStore.Transaction, T> operation =
                tx -> {
                    var state = load(tx);
                    if (state.execution != null || !key.equals(state.session.key()))
                        throw error(DurableException.Code.CONFLICT, "Session key mismatch");
                    T result = action.apply(state, tx.now());
                    if (persist) save(state);
                    return result;
                };
        return persist
                ? store.transaction(key.storageKey(), operation)
                : store.snapshot(key.storageKey(), operation);
    }

    private static State threadState(RecordStore.Transaction tx, ThreadKey key) {
        var state = load(tx);
        requireThread(state, key);
        return state;
    }

    private static void requireThread(State state, ThreadKey key) {
        if (state.execution == null || !key.equals(state.execution.definition.key()))
            throw error(DurableException.Code.CONFLICT, "Thread key mismatch");
    }

    private <T, R> R changeAndRead(
            ThreadKey key, BiFunction<State, Long, T> action, BiFunction<State, T, R> result) {
        return changeAndRead(key, null, null, action, result);
    }

    private <T, R> R changeAndRead(
            ThreadKey key,
            String operation,
            String identity,
            BiFunction<State, Long, T> action,
            BiFunction<State, T, R> result) {
        Function<RecordStore.Transaction, R> write =
                tx -> {
                    var state = threadState(tx, key);
                    T value = action.apply(state, tx.now());
                    save(state);
                    return result.apply(state, value);
                };
        return operation == null
                ? store.transaction(key.storageKey(), write)
                : store.transaction(key.storageKey(), operation, identity, write);
    }

    private static final class SessionCoordinationRequired extends RuntimeException {}

    private <T, R> R changeAndRead(
            ThreadKey key,
            boolean coordinate,
            BiFunction<State, Long, T> action,
            BiFunction<State, T, R> result) {
        if (!coordinate) {
            try {
                return changeAndRead(key, action, result);
            } catch (SessionCoordinationRequired retry) {
                // The thread-only attempt rolled back. Acquire the catalogue first.
            }
        }
        return change(
                key.session(),
                (catalogue, now) -> {
                    var state = relatedThread(catalogue, key);
                    state.catalogue = catalogue;
                    T value = action.apply(state, state.tx.now());
                    save(state);
                    return result.apply(state, value);
                });
    }

    private <T, R> R commitTransaction(
            ThreadKey key,
            String operation,
            String identity,
            BiFunction<State, Long, T> action,
            BiFunction<State, T, R> result) {
        try {
            return writeCommit(key, operation, identity, action, result);
        } catch (CommitPrerequisite prerequisite) {
            // The store has returned the connection and released its locks. The replay still
            // checks the receipt, ownership, position, and policy inside the write transaction.
            prerequisite.refresh.run();
            try {
                return writeCommit(key, operation, identity, action, result);
            } catch (CommitPrerequisite unresolved) {
                throw error(
                        DurableException.Code.UNAVAILABLE, "Commit prerequisite is still pending");
            }
        }
    }

    private <T, R> R writeCommit(
            ThreadKey key,
            String operation,
            String identity,
            BiFunction<State, Long, T> action,
            BiFunction<State, T, R> result) {
        try {
            return changeAndRead(key, operation, identity, action, result);
        } catch (SessionCoordinationRequired retry) {
            return changeAndRead(key, true, action, result);
        }
    }

    private static void save(State state) {
        var tx = state.tx;
        if (state.thread != null && !state.scheduleUnchanged) scheduleThread(state);
        if (state.activityChanged) updateActivity(state);
        for (var map :
                List.of(
                        state.threads,
                        state.turns,
                        state.admissions,
                        state.commands,
                        state.eventDigests,
                        state.executions,
                        state.messages,
                        state.projectedTools,
                        state.artifacts,
                        state.interactions,
                        state.projectedSignals)) ((TransactionMap<?>) map).flush();
        state.details.forEach(TransactionMap::flush);
        tx.put("", DurableJson.value(state));
    }

    private static void scheduleThread(State state) {
        var tx = state.tx;
        var turn = state.thread.status == Lifecycle.OPEN ? scheduleBackgroundWakeup(state) : null;
        scheduleThread(state, turn, readyAt(turn, tx.now()));
    }

    private static void scheduleThread(State state, TurnData turn, long next) {
        var tx = state.tx;
        var definition = state.thread.definition;
        if (next != state.thread.dispatchReadyAt) {
            var value = DurableJson.value(definition);
            tx.schedule(
                    readyQueue(HarnessSelector.all(definition.harness())),
                    definition.key().threadId(),
                    next,
                    value);
            tx.schedule(
                    readyQueue(HarnessSelector.exact(definition)),
                    definition.key().threadId(),
                    next,
                    value);
        }
        updateDispatch(state, next < 0 ? null : turn, next);
    }

    private static void updateActivity(State state) {
        var next = activity(state);
        if (next.equals(state.activity)) return;
        state.activity = next;
        append(
                state,
                null,
                new EventInput(
                        "thread-activity:"
                                + DurableJson.hash(state.thread.definition.key())
                                + ":"
                                + (state.sequence + 1),
                        "thread.activity_changed",
                        DurableJson.value(next)));
        state.tx.put("activity:" + positionKey(state.sequence), DurableJson.value(next));
    }

    private static SessionActivity activity(State state) {
        var turn = state.thread.status == Lifecycle.OPEN ? current(state) : null;
        if (turn != null && turn.epoch > 0 && turn.status != TurnStatus.PAUSED) {
            var blockers = interactionBlockers(state, turn);
            if (blockers.isEmpty()) return new SessionActivity(SessionPhase.RUNNING, List.of());
            var pending = blockers.stream().map(TurnBlocker::targetId).distinct().sorted().toList();
            return new SessionActivity(SessionPhase.REQUIRES_ACTION, pending);
        }
        return new SessionActivity(
                state.retriesExhausted ? SessionPhase.RETRIES_EXHAUSTED : SessionPhase.IDLE,
                List.of());
    }

    private static List<TurnBlocker> interactionBlockers(State state, TurnData turn) {
        if (!waitsForInteraction(turn)
                || turn.waiting.deadline() > 0 && turn.waiting.deadline() <= state.tx.now())
            return List.of();
        var waiting =
                turn.pendingInteractions.stream()
                        .map(state.interactions::get)
                        .filter(view -> !view.path("automatic").asBoolean())
                        .toList();
        if (waiting.stream()
                .noneMatch(view -> turn.waiting.key().equals(Interaction.effectiveSignalKey(view))))
            return List.of();
        var answered = interactionAnswered(state, turn);
        return waiting.stream()
                .filter(view -> !answered.test(view))
                .map(
                        view ->
                                new TurnBlocker(
                                        "confirmation".equals(view.path("kind").asText())
                                                ? BlockerKind.APPROVAL
                                                : BlockerKind.MANUAL_TOOL_RESULT,
                                        view.required("id").asText(),
                                        deadline(turn.waiting)))
                .toList();
    }

    private static final Set<String> MANUAL_INTERACTIONS =
            Set.of("confirmation", "external_execution");

    private enum InteractionResponse {
        NONE,
        APPLIED_APPROVAL,
        ANSWERED
    }

    private static InteractionResponse responseState(
            State state,
            String turnId,
            JsonNode interaction,
            List<Signal> matching,
            Set<String> consumed) {
        boolean manual = "external_execution".equals(interaction.path("kind").asText());
        var found = InteractionResponse.NONE;
        for (var signal : matching) {
            if (!manual
                    || !consumed.contains(signal.id())
                    || !state.eventDigests.containsKey(confirmationAppliedId(turnId, signal.id())))
                return InteractionResponse.ANSWERED;
            // An old writer could give the approval and its manual result the same key.
            found = InteractionResponse.APPLIED_APPROVAL;
        }
        return found;
    }

    private static Predicate<JsonNode> interactionAnswered(State state, TurnData turn) {
        var withdrawn = Set.copyOf(turn.withdrawn);
        var consumed = Set.copyOf(turn.consumed);
        var responses =
                turn.signals.values().stream()
                        .filter(signal -> !withdrawn.contains(signal.id()))
                        .collect(Collectors.groupingBy(Signal::key));
        return interaction ->
                responseState(
                                state,
                                turn.id,
                                interaction,
                                responses.getOrDefault(
                                        Interaction.effectiveSignalKey(interaction), List.of()),
                                consumed)
                        == InteractionResponse.ANSWERED;
    }

    private static boolean waitsForInteraction(TurnData turn) {
        return turn.status == TurnStatus.WAITING
                && turn.waiting != null
                && Interaction.isSignalKey(turn.waiting.key());
    }

    private <T> T change(ThreadKey key, BiFunction<State, Long, T> action) {
        return changeAndRead(key, action, (state, value) -> value);
    }

    private static State openThread(State catalogue, ThreadSpec specification) {
        requireOpen(catalogue.session.status(), "Session");
        var key = specification.key();
        var tx = catalogue.tx.scope(key.storageKey());
        var existing = decode(tx.get(""));
        if (existing != null) {
            requireThread(existing, key);
            if (!existing.execution.definition.equals(specification))
                throw error(DurableException.Code.CONFLICT, "Thread binding is immutable");
            return attach(existing, tx);
        }

        var thread = new ThreadData();
        thread.definition = specification;
        var policy =
                DurableJson.copy(catalogue.session.metadata())
                        .get(DelegationPolicy.SESSION_METADATA_KEY);
        if (policy != null) {
            DurableProtocol.validate("delegationPolicy", policy);
            thread.delegationPolicy = DurableJson.convert(policy, DelegationPolicy.class);
        }
        var root = new State();
        root.session = catalogue.session;
        root.execution = thread;
        var state = attach(root, tx);
        catalogue.threads.put(key.threadId(), thread);
        appendThreadLifecycle(state, "created");
        save(state);
        return state;
    }

    private static State relatedThread(State catalogue, ThreadKey key) {
        return threadState(catalogue.tx.scope(key.storageKey()), key);
    }

    private static String threadDataPrefix(ThreadKey key) {
        return "thread-data:" + DurableJson.hash(key.threadId()) + ":";
    }

    private static RecordStore.Transaction threadTransaction(
            RecordStore.Transaction tx, ThreadKey key) {
        String prefix = threadDataPrefix(key);
        return new RecordStore.Transaction() {
            public long now() {
                return tx.now();
            }

            public JsonNode get(String part) {
                return tx.get(prefix + part);
            }

            public void put(String part, JsonNode value) {
                tx.put(prefix + part, value);
            }

            public List<String> keys(String part, String after, int limit) {
                return tx.keys(prefix + part, after == null ? null : prefix + after, limit).stream()
                        .map(value -> value.substring(prefix.length()))
                        .toList();
            }

            public List<RecordStore.Part> parts(String part, String after, int limit) {
                return tx
                        .parts(prefix + part, after == null ? null : prefix + after, limit)
                        .stream()
                        .map(
                                value ->
                                        new RecordStore.Part(
                                                value.key().substring(prefix.length()),
                                                value.value()))
                        .toList();
            }

            public void schedule(String queue, String workId, long readyAt, JsonNode value) {
                throw new UnsupportedOperationException("Schedule through the Session transaction");
            }
        };
    }

    private static void requireOpen(Lifecycle status, String kind) {
        if (status != Lifecycle.OPEN)
            throw error(DurableException.Code.CONFLICT, kind + " is closed");
    }

    private static State decode(JsonNode value) {
        if (value == null || value.isNull()) return null;
        var format = value.path("format");
        if (!format.isIntegralNumber()
                || !format.canConvertToInt()
                || format.intValue() != STATE_FORMAT)
            throw error(DurableException.Code.INCOMPATIBLE, "Unsupported backend state version");
        return DurableJson.convert(value, State.class);
    }

    @Override
    public SessionView create(SessionSpec specification) {
        Objects.requireNonNull(specification);
        String digest = DurableJson.hash(specification);
        return store.transaction(
                specification.key().storageKey(),
                tx -> {
                    State existing = decode(tx.get(""));
                    if (existing != null) {
                        equal(
                                existing.creationDigest,
                                digest,
                                "Session creation specification changed");
                        return existing.session;
                    }
                    State state = createState(specification, digest, tx);
                    save(state);
                    return state.session;
                });
    }

    private static State createState(
            SessionSpec specification, String digest, RecordStore.Transaction tx) {
        State state = attach(new State(), tx);
        state.session =
                new SessionView(
                        specification.key(),
                        "main",
                        Lifecycle.OPEN,
                        DurableJson.copy(specification.metadata()));
        state.creationDigest = digest;
        appendSessionLifecycle(state, "created");
        var primary = new ThreadKey(specification.key(), "main");
        openThread(state, new ThreadSpec(primary, specification.primaryBinding()));
        return state;
    }

    @Override
    public ThreadView createThread(ThreadSpec specification) {
        Objects.requireNonNull(specification);
        return change(
                specification.key().session(),
                (catalogue, now) -> openThread(catalogue, specification).thread.view());
    }

    @Override
    public ThreadView thread(ThreadKey key) {
        return inspect(key, (s, n) -> s.thread.view());
    }

    @Override
    public ThreadPage threads(SessionKey key, String after, int count) {
        limit(count);
        return inspect(
                key,
                (s, n) -> {
                    String scope = key.storageKey() + ":threads";
                    var keys = s.tx.keys("thread:", pagePosition(after, scope), count);
                    return new ThreadPage(
                            keys.stream()
                                    .map(
                                            k ->
                                                    DurableJson.convert(
                                                                    s.tx.get(k).path("value"),
                                                                    ThreadData.class)
                                                            .definition
                                                            .key())
                                    .map(thread -> relatedThread(s, thread).thread.view())
                                    .toList(),
                            keys.size() == count
                                    ? pageCursor(scope, keys.get(keys.size() - 1))
                                    : null);
                });
    }

    @Override
    public ThreadView closeThread(ThreadKey key) {
        return change(
                key,
                (s, n) -> {
                    if (s.thread.status == Lifecycle.CLOSED) return s.thread.view();
                    if (current(s) != null)
                        throw error(DurableException.Code.CONFLICT, "Thread has unfinished Turns");
                    s.thread.status = Lifecycle.CLOSED;
                    appendThreadLifecycle(s, "closed");
                    return s.thread.view();
                });
    }

    @Override
    public SessionView closeSession(SessionKey key) {
        return change(
                key,
                (s, n) -> {
                    if (s.session.status() == Lifecycle.CLOSED) return s.session;
                    for (var registered : s.threads.values()) {
                        var state = relatedThread(s, registered.definition.key());
                        if (current(state) != null)
                            throw error(
                                    DurableException.Code.CONFLICT, "Session has unfinished Turns");
                        state.thread.sessionClosed = true;
                        state.scheduleUnchanged = true;
                        save(state);
                    }
                    s.session =
                            new SessionView(
                                    key,
                                    s.session.primaryThreadId(),
                                    Lifecycle.CLOSED,
                                    s.session.metadata());
                    appendSessionLifecycle(s, "closed");
                    return s.session;
                });
    }

    @Override
    public TurnReceipt submit(ThreadKey key, String requestId, JsonNode input) {
        return submitUpdate(key, requestId, input, Duration.ZERO, null).receipt();
    }

    @Override
    public SubmissionUpdate submitUpdate(
            ThreadKey key,
            String requestId,
            JsonNode input,
            Duration publicationGrace,
            AdmissionPolicy admission) {
        long grace = publicationGrace == null ? 0 : publicationGrace.toMillis();
        if (grace < 0) throw error(DurableException.Code.INVALID, "Negative publication grace");
        return changeAndRead(
                key,
                (state, now) -> {
                    long admitted = state.thread.admitted;
                    var receipt = submit(state, key, requestId, input);
                    if (admission != null) admission.check(state.tx, receipt);
                    if (state.thread.admitted == admitted) state.scheduleUnchanged = true;
                    return receipt;
                },
                (state, receipt) -> {
                    var schedule =
                            state.scheduleUnchanged
                                    ? null
                                    : dispatchSchedule(state, state.tx.now());
                    boolean first =
                            schedule != null
                                    && schedule.delayMillis() == 0
                                    && schedule.dispatch().turnId().equals(receipt.turnId());
                    if (first && grace > 0) {
                        long until = Math.addExact(state.tx.now(), grace);
                        reservePublication(state, schedule.dispatch(), until);
                        schedule = new DispatchSchedule(schedule.dispatch(), 0, until);
                        state.tx.put("", DurableJson.value(state));
                    }
                    return new SubmissionUpdate(receipt, schedule, first);
                });
    }

    private static TurnReceipt submit(
            State state, ThreadKey key, String requestId, JsonNode input) {
        return submit(state, key, requestId, input, false);
    }

    private static TurnReceipt submit(
            State state,
            ThreadKey key,
            String requestId,
            JsonNode input,
            boolean backgroundWakeup) {
        DurableJson.text(requestId, "requestId");
        JsonNode frozen = DurableJson.copy(input);
        String digest = DurableJson.hash(List.of(key, frozen, backgroundWakeup));
        String id = "turn_" + UUID.randomUUID();
        if (state.commands.containsKey("control:" + requestId))
            throw error(
                    DurableException.Code.CONFLICT,
                    "Request identity belongs to a control operation");
        Admission prior = state.admissions.get(requestId);
        if (prior != null) {
            equal(prior.digest(), digest, "Request content changed");
            return prior.receipt();
        }
        if (state.thread.sessionClosed)
            throw error(DurableException.Code.CONFLICT, "Session is closed");
        requireOpen(state.thread.status, "Thread");
        TurnData turn = new TurnData();
        state.dispatchReason = TurnDispatch.Reason.SUBMIT;
        turn.id = id;
        turn.toolProjectionsIndexed = true;
        turn.threadId = key.threadId();
        turn.backgroundWakeup = backgroundWakeup;
        state.tx.put(inputPart(id), frozen);
        turn.inputRequestId = requestId;
        // Order new admissions by storage time, not lexical Session/Thread identity.
        turn.nextAttemptAt = state.tx.now();
        if (state.thread.settled == state.thread.admitted) state.thread.head = turn;
        else state.turns.write(id, turn);
        state.threadTx.put("queue:" + positionKey(++state.thread.admitted), DurableJson.value(id));
        state.tx.put("turn-order:" + positionKey(++state.admitted), DurableJson.value(id));
        TurnReceipt receipt = new TurnReceipt(key, requestId, id);
        state.admissions.put(requestId, new Admission(digest, receipt));
        append(
                state,
                turn,
                new EventInput(
                        "admitted:" + id,
                        "turn.queued",
                        DurableJson.value(
                                backgroundWakeup
                                        ? Map.of("requestId", requestId, "source", "background")
                                        : Map.of("requestId", requestId))));
        if (!backgroundWakeup && frozen.has("schemaVersion") && frozen.has("content")) {
            DurableProtocol.validate("input", frozen);
            inputMessage(state, turn, requestId, "submit", frozen);
        }
        return receipt;
    }

    @Override
    public List<SessionView> sessions(String after, int limit) {
        limit(limit);
        var definitions = new ArrayList<SessionView>();
        for (String key : store.keys("session:", after, limit))
            store.transact(
                    key,
                    row -> {
                        State state = decode(row.value());
                        if (state != null) definitions.add(state.session);
                        return new RecordStore.Update<>(row.value(), null);
                    });
        return List.copyOf(definitions);
    }

    @Override
    public SessionView session(SessionKey key) {
        return inspect(key, (s, n) -> s.session);
    }

    @Override
    public SessionPage listSessions(String namespace, String after, int count) {
        DurableJson.text(namespace, "namespace");
        limit(count);
        String prefix = "session:" + DurableJson.hash(namespace) + ":";
        String position = pagePosition(after, prefix);
        var keys = store.keys(prefix, position, count);
        var result = new ArrayList<SessionView>();
        for (String key : keys)
            store.snapshot(
                    key,
                    tx -> {
                        var state = decode(tx.get(""));
                        if (state != null && namespace.equals(state.session.key().namespace()))
                            result.add(state.session);
                        return null;
                    });
        return new SessionPage(
                List.copyOf(result),
                keys.size() == count ? pageCursor(prefix, keys.get(keys.size() - 1)) : null);
    }

    @Override
    public TurnPage turns(ThreadKey key, String after, int count) {
        limit(count);
        return inspect(
                key,
                (s, n) -> {
                    String scope = key.storageKey() + ":turns";
                    var page = s.threadTx.parts("queue:", pagePosition(after, scope), count);
                    var items =
                            page.stream()
                                    .map(k -> view(s, requireTurn(s, k.value().asText())))
                                    .toList();
                    return new TurnPage(
                            items,
                            page.size() == count
                                    ? pageCursor(scope, page.get(page.size() - 1).key())
                                    : null);
                });
    }

    @Override
    public HistoryPage history(ThreadKey key, String after, int count) {
        limit(count);
        return inspect(
                key,
                (s, n) -> {
                    String scope = key.storageKey() + ":history";
                    var page =
                            s.threadTx.parts("message-order:", pagePosition(after, scope), count);
                    var items =
                            page.stream()
                                    .map(k -> DurableJson.copy(s.messages.get(k.value().asText())))
                                    .toList();
                    return new HistoryPage(
                            items,
                            page.size() == count
                                    ? pageCursor(scope, page.get(page.size() - 1).key())
                                    : null);
                });
    }

    private static String pageCursor(String scope, String position) {
        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(
                        DurableJson.value(List.of(scope, position))
                                .toString()
                                .getBytes(StandardCharsets.UTF_8));
    }

    private static String pagePosition(String cursor, String scope) {
        if (cursor == null) return null;
        try {
            var decoded =
                    DurableJson.parse(
                            new String(
                                    Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8));
            if (!decoded.isArray()
                    || decoded.size() != 2
                    || !scope.equals(decoded.get(0).asText())
                    || !decoded.get(1).isTextual()) throw new IllegalArgumentException();
            return decoded.get(1).asText();
        } catch (RuntimeException invalid) {
            throw error(
                    DurableException.Code.INVALID,
                    "Pagination cursor belongs to another query or is malformed");
        }
    }

    @Override
    public List<Interaction> interactions(ThreadKey key, String turnId) {
        return interactions(key, turnId, false);
    }

    @Override
    public List<Interaction> answerableInteractions(ThreadKey key, String turnId) {
        return interactions(key, turnId, true);
    }

    private List<Interaction> interactions(ThreadKey key, String turnId, boolean answerableOnly) {
        return inspect(
                key,
                (s, n) -> {
                    var turn = requireTurn(s, turnId);
                    if (turn.pendingInteractions.isEmpty()
                            || answerableOnly && (turn.status.terminal() || turn.cancel))
                        return List.of();
                    var answered = answerableOnly ? interactionAnswered(s, turn) : null;
                    return turn.pendingInteractions.stream()
                            .map(s.interactions::get)
                            .filter(
                                    v ->
                                            !answerableOnly
                                                    || (!v.path("automatic").asBoolean()
                                                            && MANUAL_INTERACTIONS.contains(
                                                                    v.path("kind").asText())
                                                            && !answered.test(v)))
                            .map(Interaction::publicView)
                            .map(v -> DurableJson.convert(v, Interaction.class))
                            .toList();
                });
    }

    @Override
    public CommandReceipt control(ThreadKey key, ControlCommand command) {
        return controlUpdate(key, command).receipt();
    }

    @Override
    public ControlUpdate controlUpdate(ThreadKey key, ControlCommand command) {
        DurableProtocol.validate("controlCommand", command);
        return changeAndRead(
                key,
                (s, n) -> {
                    if (s.admissions.containsKey(command.requestId()))
                        throw error(
                                DurableException.Code.CONFLICT,
                                "Request identity belongs to a submission");
                    String identity = "control:" + command.requestId();
                    String digest = DurableJson.hash(List.of(key, command));
                    String receiptKey = "control-receipt:" + DurableJson.hash(command.requestId());
                    TurnData turn = requireTurn(s, command.turnId());
                    if (s.commands.containsKey(identity)) {
                        equal(s.commands.get(identity), digest, "Command identity/content changed");
                        return new ControlUpdate(
                                DurableJson.convert(s.tx.get(receiptKey), CommandReceipt.class),
                                ownerSignal(key, turn, s.sequence, n),
                                null);
                    }
                    TurnData editedInput = null;
                    if (command.kind() == ControlKind.CANCEL) {
                        cancel(s, turn.id, command.requestId());
                    } else {
                        if (turn.status.terminal() || turn.cancel)
                            throw error(
                                    DurableException.Code.CONFLICT,
                                    "Turn is terminal or cancelling");
                        switch (command.kind()) {
                            case STEER, STEER_QUEUED, INJECT -> {
                                if (turn.epoch == 0 || current(s) != turn)
                                    throw error(
                                            DurableException.Code.CONFLICT,
                                            "Input adjustment requires the active Turn");
                                requireSupplementalInputs(turn);
                                if (command.kind() == ControlKind.STEER_QUEUED) {
                                    editedInput = convertQueuedTurn(s, turn, command);
                                    break;
                                }
                                String kind =
                                        command.kind() == ControlKind.STEER ? "steer" : "inject";
                                acceptInput(s, turn, command.requestId(), kind, command.value());
                            }
                            case EDIT_QUEUED -> {
                                requireEditableInput(s, turn, command.expectedRevision());
                                s.tx.put(inputPart(turn.id), command.value());
                                turn.inputRevision++;
                                turn.revision++;
                                inputMessage(
                                        s, turn, turn.inputRequestId, "submit", command.value());
                                editedInput = turn;
                            }
                            case WITHDRAW -> {
                                var signal = turn.signals.get(command.target());
                                if (signal == null)
                                    throw error(
                                            DurableException.Code.NOT_FOUND, "Signal not found");
                                if (WaitCondition.NATIVE_TOOL_RECONCILIATION.equals(signal.key()))
                                    throw error(
                                            DurableException.Code.INVALID,
                                            "Native reconciliation is host-managed");
                                withdraw(s, turn.id, command.target(), command.requestId());
                            }
                            case RESPOND -> {
                                var interaction = s.interactions.get(command.target());
                                if (interaction == null
                                        || !turn.id.equals(interaction.path("turnId").asText()))
                                    throw error(
                                            DurableException.Code.NOT_FOUND,
                                            "Interaction not found in Turn");
                                if (!"pending".equals(interaction.path("status").asText())
                                        || interaction.path("automatic").asBoolean())
                                    throw error(
                                            DurableException.Code.CONFLICT,
                                            "Interaction is resolved or managed by Worker");
                                String kind = interaction.path("kind").asText();
                                if ("confirmation".equals(kind) && !command.value().isBoolean())
                                    throw error(
                                            DurableException.Code.INVALID,
                                            "Confirmation requires a boolean");
                                if (!MANUAL_INTERACTIONS.contains(kind))
                                    throw error(
                                            DurableException.Code.INCOMPATIBLE,
                                            "Unsupported interaction kind");
                                var value = command.value();
                                boolean structuredTool = ToolResponse.matches(value);
                                if (structuredTool) DurableProtocol.validate("toolResponse", value);
                                String waitKey = Interaction.effectiveSignalKey(interaction);
                                var withdrawn = Set.copyOf(turn.withdrawn);
                                var matching =
                                        turn.signals.values().stream()
                                                .filter(
                                                        signal ->
                                                                waitKey.equals(signal.key())
                                                                        && !withdrawn.contains(
                                                                                signal.id()))
                                                .toList();
                                var prior =
                                        responseState(
                                                s,
                                                turn.id,
                                                interaction,
                                                matching,
                                                Set.copyOf(turn.consumed));
                                if (prior == InteractionResponse.APPLIED_APPROVAL
                                        && value.isBoolean())
                                    throw error(
                                            DurableException.Code.CONFLICT,
                                            "This ID also identified an approval. Submit a typed"
                                                    + " tool response for a boolean result.");
                                if (prior == InteractionResponse.ANSWERED)
                                    throw error(
                                            DurableException.Code.CONFLICT,
                                            "Interaction already has a response");
                                acceptSignal(
                                        s,
                                        turn,
                                        new Signal(command.requestId(), waitKey, command.value()));
                                inputMessage(
                                        s,
                                        turn,
                                        command.requestId(),
                                        "respond",
                                        structuredTool
                                                ? value
                                                : DurableJson.value(
                                                        DurableMessages.Input.text(
                                                                value.isTextual()
                                                                        ? value.asText()
                                                                        : value.toString())),
                                        command.target());
                            }
                            case PAUSE -> pause(s, turn, command.requestId(), n);
                            case RESUME -> resume(s, turn, command, n);
                            case SIGNAL -> {
                                if (!command.target().startsWith("x."))
                                    throw error(
                                            DurableException.Code.INVALID,
                                            "Extension signals require x. namespace");
                                acceptSignal(
                                        s,
                                        turn,
                                        new Signal(
                                                command.requestId(),
                                                command.target(),
                                                command.value()));
                            }
                            default ->
                                    throw error(
                                            DurableException.Code.INVALID,
                                            "Invalid control operation");
                        }
                    }
                    var receipt =
                            new CommandReceipt(
                                    command.requestId(),
                                    turn.id,
                                    command.kind().name(),
                                    "accepted",
                                    cursor(s, s.sequence),
                                    editedInput == null || editedInput == turn
                                            ? null
                                            : editedInput.id,
                                    editedInput == null ? null : submissionMessageId(editedInput),
                                    editedInput == null ? null : editedInput.inputRevision,
                                    n);
                    s.dispatchReason =
                            switch (command.kind()) {
                                case STEER, STEER_QUEUED -> TurnDispatch.Reason.STEER;
                                case RESUME -> TurnDispatch.Reason.RESUME;
                                case RESPOND -> TurnDispatch.Reason.RESPONSE;
                                case SIGNAL -> TurnDispatch.Reason.SIGNAL;
                                default -> TurnDispatch.Reason.CONTROL;
                            };
                    s.commands.put(identity, digest);
                    s.tx.put(receiptKey, DurableJson.value(receipt));
                    return new ControlUpdate(receipt, ownerSignal(key, turn, s.sequence, n), null);
                },
                (state, update) ->
                        new ControlUpdate(
                                update.receipt(),
                                update.signal(),
                                dispatchSchedule(state, state.tx.now())));
    }

    private static ObjectNode requireEditableInput(State s, TurnData turn, long revision) {
        if (turn.status != TurnStatus.QUEUED
                || turn.epoch != 0
                || turn.parent != null
                || turn.backgroundWakeup
                || turn.inputRevision != revision)
            throw error(DurableException.Code.CONFLICT, "Queued Turn or input revision changed");
        if (!(s.messages.get(submissionMessageId(turn)) instanceof ObjectNode message))
            throw error(DurableException.Code.CONFLICT, "Queued submission has no user input");
        return message;
    }

    private static TurnData convertQueuedTurn(State s, TurnData active, ControlCommand command) {
        TurnData queued = requireTurn(s, command.target());
        var message = requireEditableInput(s, queued, command.expectedRevision());
        String messageId = submissionMessageId(queued);
        ObjectNode reassigned = message.deepCopy();
        reassigned.put("turnId", active.id);
        reassigned.put("inputKind", "steer");
        queued.status = TurnStatus.CONVERTED;
        queued.revision++;
        acceptSignal(
                s,
                active,
                new Signal(
                        command.requestId(),
                        "input:steer",
                        s.tx.get(inputPart(queued.id)),
                        messageId));
        append(
                s,
                queued,
                new EventInput(
                        "converted:" + queued.id,
                        "turn.converted",
                        DurableJson.value(
                                Map.of(
                                        "operationId",
                                        command.requestId(),
                                        "message",
                                        reassigned))));
        return queued;
    }

    private static String inputPart(String turnId) {
        return TransactionMap.partKey("turn-input:", turnId);
    }

    private static String submissionMessageId(TurnData turn) {
        return turn.backgroundWakeup
                ? null
                : inputMessageId(turn.id, turn.inputRequestId, "submit");
    }

    private static String inputMessageId(String turnId, String requestId, String kind) {
        return "input:" + DurableJson.hash(List.of(turnId, requestId, kind));
    }

    private static void inputMessage(
            State s, TurnData turn, String requestId, String kind, JsonNode input) {
        inputMessage(s, turn, requestId, kind, input, null);
    }

    private static void inputMessage(
            State s,
            TurnData turn,
            String requestId,
            String kind,
            JsonNode input,
            String interactionId) {
        String id = inputMessageId(turn.id, requestId, kind);
        long revision = "submit".equals(kind) ? turn.inputRevision : 0;
        var toolResult =
                "respond".equals(kind) && ToolResponse.matches(input)
                        ? DurableJson.convert(input, ToolResponse.class)
                        : null;
        var content =
                toolResult == null
                        ? DurableJson.convert(input, DurableMessages.Input.class).content()
                        : toolResult.content();
        var message =
                new DurableMessages.Message("1", id, toolResult == null ? "user" : "tool", content);
        String text =
                content.stream()
                        .filter(v -> v instanceof DurableMessages.Text)
                        .map(v -> ((DurableMessages.Text) v).text())
                        .collect(Collectors.joining());
        var data =
                (ObjectNode)
                        DurableJson.value(
                                Map.of(
                                        "messageId",
                                        id,
                                        "attempt",
                                        0,
                                        "revision",
                                        revision,
                                        "text",
                                        text,
                                        "message",
                                        message,
                                        "requestId",
                                        requestId,
                                        "inputKind",
                                        kind));
        if (interactionId != null) data.put("interactionId", interactionId);
        if (toolResult != null) data.put("toolError", toolResult.error());
        String eventId = revision == 0 ? id : id + ":" + revision;
        append(s, turn, new EventInput(eventId, "message.completed", data));
    }

    @Override
    public Optional<TurnReceipt> admission(ThreadKey thread, String requestId) {
        return inspect(
                thread,
                (state, now) ->
                        Optional.ofNullable(state.admissions.get(requestId))
                                .map(Admission::receipt));
    }

    @Override
    public TurnView turn(ThreadKey key, String id) {
        return inspect(key, (s, n) -> view(s, requireTurn(s, id)));
    }

    @Override
    public TurnProgress turnProgress(ThreadKey key, String id) {
        return inspect(
                key,
                (s, now) -> {
                    var turn = requireTurn(s, id);
                    return new TurnProgress(
                            view(s, turn),
                            cursor(s, s.sequence),
                            turn.owner != null && turn.expiresAt > now,
                            blockers(s, turn, now),
                            turn.verifications.values().stream()
                                    .sorted(
                                            Comparator.comparingLong(VerificationView::recordedAt)
                                                    .thenComparing(
                                                            VerificationView::verificationId))
                                    .toList());
                });
    }

    private static List<TurnBlocker> blockers(State state, TurnData turn, long now) {
        if (turn.status.terminal()) return List.of();
        var head = current(state);
        if (head != null && !turn.id.equals(head.id))
            return List.of(new TurnBlocker(BlockerKind.QUEUE_HEAD, head.id, null));
        if (turn.status == TurnStatus.PAUSED)
            return List.of(new TurnBlocker(BlockerKind.PAUSED, turn.id, null));
        var blockers = new ArrayList<TurnBlocker>();
        if (waitsForInteraction(turn)) {
            blockers.addAll(interactionBlockers(state, turn));
        } else if (turn.waiting != null && !waitSatisfied(turn, turn.waiting, now)) {
            var wait = turn.waiting;
            if (awaitingNativeToolReconciliation(turn)) {
                var targets = wait.targets().isEmpty() ? List.of(turn.id) : wait.targets();
                for (var target : targets)
                    blockers.add(
                            new TurnBlocker(BlockerKind.NATIVE_TOOL_RECONCILIATION, target, null));
            } else if (wait.key().startsWith("model-ready:")) {
                blockers.add(new TurnBlocker(BlockerKind.MODEL_REPLY, null, deadline(wait)));
            } else if (!turn.cancel) {
                blockers.add(new TurnBlocker(BlockerKind.SIGNAL, wait.key(), deadline(wait)));
            }
        }
        for (var tool : turn.tools.values()) {
            var result = tool.result.state();
            if (result.terminal()) continue;
            if (tool.jobWait != null) {
                if (tool.jobWait.outcome() == null && tool.jobWait.deadline() > now)
                    blockers.add(
                            new TurnBlocker(
                                    BlockerKind.JOB,
                                    tool.jobWait.jobId(),
                                    tool.jobWait.deadline()));
                continue;
            }
            var kind =
                    result == ExecutionState.UNKNOWN
                            ? BlockerKind.TOOL_OUTCOME_UNCONFIRMED
                            : tool.attempted
                                    ? BlockerKind.TOOL_EXECUTION
                                    : BlockerKind.TOOL_DISPATCH;
            blockers.add(new TurnBlocker(kind, tool.request.executionId(), null));
        }
        if (!turn.cancel
                && turn.recovery != null
                && turn.recovery.retryAllowed()
                && turn.recovery.retryAt() > now)
            blockers.add(
                    new TurnBlocker(BlockerKind.RETRY_BACKOFF, turn.id, turn.recovery.retryAt()));
        return blockers;
    }

    private static Long deadline(WaitCondition wait) {
        return wait.deadline() > 0 ? wait.deadline() : null;
    }

    private static InvocationRecords invocations(State state, TurnData turn) {
        return invocations(state, turn, event -> append(state, turn, event));
    }

    private static InvocationRecords invocations(
            State state, TurnData turn, Consumer<EventInput> emit) {
        return new InvocationRecords(state.threadTx, state.thread.definition.key(), turn, emit);
    }

    @Override
    public RunView prepareRun(Lease lease, String requestId) {
        return change(
                lease.thread(),
                (s, now) -> {
                    var turn = owned(s, lease, now);
                    s.scheduleUnchanged = true;
                    return invocations(s, turn).prepare(requestId, now);
                });
    }

    @Override
    public RunView run(ThreadKey key, String turnId, String runId) {
        return inspect(key, (s, now) -> invocations(s, requireTurn(s, turnId)).run(runId));
    }

    @Override
    public RunPage runs(ThreadKey key, String turnId, String after, int count) {
        limit(count);
        return inspect(
                key,
                (s, now) -> {
                    var records = invocations(s, requireTurn(s, turnId));
                    String scope = key.storageKey() + ":runs:" + turnId;
                    var page =
                            s.threadTx.parts(records.runOrder(), pagePosition(after, scope), count);
                    return new RunPage(
                            page.stream().map(k -> records.run(k.value().asText())).toList(),
                            page.size() == count
                                    ? pageCursor(scope, page.get(page.size() - 1).key())
                                    : null);
                });
    }

    @Override
    public StepView step(ThreadKey key, String turnId, String runId, String stepId) {
        return inspect(key, (s, now) -> invocations(s, requireTurn(s, turnId)).step(runId, stepId));
    }

    @Override
    public StepPage steps(ThreadKey key, String turnId, String runId, String after, int count) {
        limit(count);
        return inspect(
                key,
                (s, now) -> {
                    var records = invocations(s, requireTurn(s, turnId));
                    String scope = key.storageKey() + ":steps:" + turnId + ":" + runId;
                    var page =
                            s.threadTx.parts(
                                    records.stepOrder(runId), pagePosition(after, scope), count);
                    return new StepPage(
                            page.stream()
                                    .map(k -> records.step(runId, k.value().asText()))
                                    .toList(),
                            page.size() == count
                                    ? pageCursor(scope, page.get(page.size() - 1).key())
                                    : null);
                });
    }

    @Override
    public ModelCallView modelCall(ThreadKey key, String turnId, String runId, String modelCallId) {
        DurableJson.text(modelCallId, "modelCallId");
        return inspect(
                key,
                (s, now) -> invocations(s, requireTurn(s, turnId)).modelCall(runId, modelCallId));
    }

    @Override
    public ModelCallPage modelCalls(
            ThreadKey key, String turnId, String runId, String stepId, String after, int count) {
        limit(count);
        return inspect(
                key,
                (s, now) -> {
                    var records = invocations(s, requireTurn(s, turnId));
                    String order = records.modelOrder(runId, stepId);
                    String scope = key.storageKey() + ":models:" + turnId + ":" + order;
                    var page = s.threadTx.parts(order, pagePosition(after, scope), count);
                    return new ModelCallPage(
                            page.stream()
                                    .map(k -> records.modelCall(runId, k.value().asText()))
                                    .toList(),
                            page.size() == count
                                    ? pageCursor(scope, page.get(page.size() - 1).key())
                                    : null);
                });
    }

    private static void updateDispatch(State state, TurnData turn, long readyAt) {
        ThreadData thread = state.thread;
        ThreadKey key = thread.definition.key();
        long leaseEpoch = turn == null || turn.owner == null ? 0 : turn.epoch;
        boolean samePhase =
                turn != null
                        && thread.dispatch != null
                        && thread.dispatch.turnId().equals(turn.id)
                        && thread.dispatchLeaseEpoch == leaseEpoch
                        && (leaseEpoch != 0 || thread.dispatchReadyAt == readyAt);
        if (samePhase && thread.dispatchReadyAt == readyAt) return;
        if (turn == null && thread.dispatch == null) return;
        if (!samePhase) {
            thread.dispatch =
                    turn == null
                            ? null
                            : new TurnDispatch(
                                    TurnDispatch.VERSION,
                                    key,
                                    thread.definition.binding(),
                                    turn.id,
                                    ++thread.dispatchGeneration,
                                    turn.revision,
                                    state.dispatchReason);
        }
        thread.dispatchLeaseEpoch = leaseEpoch;
        thread.dispatchReadyAt = readyAt;
        thread.dispatchEligibleAt = turn == null ? null : Math.max(state.tx.now(), readyAt);
        state.firstHandoffPublication =
                state.handoffPublicationGrace > 0
                        && !samePhase
                        && turn != null
                        && turn.status == TurnStatus.QUEUED
                        && leaseEpoch == 0
                        && readyAt <= state.tx.now();
        thread.dispatchPublicationAt =
                state.firstHandoffPublication
                        ? Math.addExact(state.tx.now(), state.handoffPublicationGrace)
                        : readyAt;
        state.tx.schedule(
                DISPATCH_QUEUE,
                key.threadId(),
                thread.dispatchPublicationAt,
                DurableJson.value(thread.dispatch));
    }

    @Override
    public List<TurnDispatch> pendingDispatches(int limit) {
        limit(limit);
        return store.ready(DISPATCH_QUEUE, limit).stream()
                .map(work -> DurableJson.convert(work.value(), TurnDispatch.class))
                .toList();
    }

    @Override
    public Optional<TurnDispatch> pendingDispatch(ThreadKey key) {
        return inspect(
                key,
                (s, now) ->
                        s.thread.dispatchPublicationAt < 0 || s.thread.dispatchPublicationAt > now
                                ? Optional.empty()
                                : Optional.ofNullable(s.thread.dispatch));
    }

    @Override
    public Optional<DispatchSchedule> dispatchSchedule(ThreadKey key) {
        return inspect(key, (s, now) -> Optional.ofNullable(dispatchSchedule(s, now)));
    }

    private static DispatchSchedule dispatchSchedule(State state, long now) {
        return state.thread.dispatch == null || state.thread.dispatchPublicationAt < 0
                ? null
                : new DispatchSchedule(
                        state.thread.dispatch,
                        Math.max(0, state.thread.dispatchPublicationAt - now),
                        0,
                        state.thread.dispatchLeaseEpoch != 0);
    }

    @Override
    public Optional<TurnSignal> ownerSignal(ThreadKey key, String turnId) {
        return inspect(
                key,
                (s, now) -> {
                    var turn = lookupTurn(s, turnId);
                    return turn == null || !key.threadId().equals(turn.threadId)
                            ? Optional.empty()
                            : Optional.ofNullable(ownerSignal(key, turn, s.sequence, now));
                });
    }

    private static TurnSignal ownerSignal(
            ThreadKey thread, TurnData turn, long sequence, long now) {
        if (turn.owner == null || turn.expiresAt <= now || turn.status.terminal()) return null;
        return new TurnSignal(
                thread,
                turn.id,
                turn.owner,
                turn.epoch,
                turn.revision,
                sequence,
                turn.status,
                turn.cancel);
    }

    @Override
    public long reserveDispatch(TurnDispatch dispatch, Duration retry, long expectedUntil) {
        long retryMillis = positive(retry);
        return change(
                dispatch.thread(),
                (s, now) -> {
                    s.scheduleUnchanged = true;
                    if (!dispatch.equals(s.thread.dispatch)
                            || s.thread.dispatchPublicationAt < 0
                            || (expectedUntil == 0
                                    ? s.thread.dispatchPublicationAt > now
                                    : s.thread.dispatchPublicationAt != expectedUntil)) return 0L;
                    long next = Math.addExact(now, retryMillis);
                    reservePublication(s, dispatch, next);
                    return next;
                });
    }

    @Override
    public void confirmDispatch(TurnDispatch dispatch) {
        change(
                dispatch.thread(),
                (state, now) -> {
                    state.scheduleUnchanged = true;
                    if (dispatch.equals(state.thread.dispatch)
                            && state.thread.dispatchPublicationAt >= 0)
                        reservePublication(state, dispatch, -1);
                    return null;
                });
    }

    private static void reservePublication(State state, TurnDispatch dispatch, long next) {
        state.thread.dispatchPublicationAt = next;
        state.tx.schedule(
                DISPATCH_QUEUE, dispatch.thread().threadId(), next, DurableJson.value(dispatch));
    }

    @Override
    public Optional<Lease> claim(ThreadKey key, String owner, Duration duration) {
        return claimOutcome(key, owner, duration).ownership();
    }

    @Override
    public Optional<Lease> claim(TurnDispatch dispatch, String owner, Duration duration) {
        return claimOutcome(dispatch, owner, duration).ownership();
    }

    @Override
    public ClaimOutcome claimOutcome(ThreadKey thread, String owner, Duration duration) {
        return claimOutcome(thread, owner, duration, null);
    }

    @Override
    public ClaimOutcome claimOutcome(
            ThreadKey thread, String owner, Duration duration, RecoveryPolicy policy) {
        return claimForExecution(thread, null, owner, duration, policy, null);
    }

    @Override
    public ClaimOutcome claimOutcome(TurnDispatch dispatch, String owner, Duration duration) {
        return claimOutcome(dispatch, owner, duration, null);
    }

    @Override
    public ClaimOutcome claimOutcome(
            TurnDispatch dispatch, String owner, Duration duration, RecoveryPolicy policy) {
        return claimForExecution(dispatch.thread(), dispatch, owner, duration, policy, null);
    }

    @Override
    public ClaimOutcome claimForExecution(
            ThreadKey key,
            TurnDispatch dispatch,
            String owner,
            Duration duration,
            RecoveryPolicy policy,
            HarnessAdapter.Features features) {
        DurableJson.text(owner, "owner");
        long ttl = positive(duration);
        store.boundIdleTransactionTime(duration);
        return changeAndRead(
                key,
                "claim",
                dispatch == null ? key.storageKey() : dispatch.turnId(),
                (s, now) -> {
                    TurnData turn = current(s);
                    if (turn == null) return ClaimOutcome.unavailable(ClaimStatus.NO_WORK);
                    if (Objects.equals(turn.owner, owner)
                            && turn.expiresAt > now
                            && (dispatch == null || dispatch.turnId().equals(turn.id)))
                        return claimed(s, turn, key, now, ClaimStatus.REUSED, null);
                    if (dispatch != null && !dispatch.equals(s.thread.dispatch))
                        return ClaimOutcome.unavailable(ClaimStatus.STALE_DISPATCH);
                    if (turn.owner != null && turn.expiresAt > now)
                        return ClaimOutcome.unavailable(ClaimStatus.LEASE_HELD);
                    long ready = readyAt(turn, now);
                    if (ready < 0) return ClaimOutcome.unavailable(ClaimStatus.WAITING);
                    if (ready > now) return ClaimOutcome.unavailable(ClaimStatus.NOT_DUE);
                    if (features != null) {
                        if (turn.features != null && !turn.features.equals(features))
                            throw error(
                                    DurableException.Code.INCOMPATIBLE,
                                    "Harness features changed during Turn");
                        turn.features = features;
                    }
                    if (!turn.cancel) attachBackgroundInputs(s, turn);
                    Long eligibleAt = s.thread.dispatchEligibleAt;
                    if (turn.claimPolicy == null)
                        turn.claimPolicy =
                                policy == null ? DurableTypes.RecoveryPolicy.defaults() : policy;
                    var records = invocations(s, turn);
                    if (turn.owner != null
                            && turn.lastRunId != null
                            && !records.run(turn.lastRunId).status().terminal()
                            && (turn.recovery == null || turn.recovery.retryAllowed())) {
                        var lostPolicy =
                                turn.recovery == null ? turn.claimPolicy : turn.recovery.policy();
                        if (++turn.consecutiveLostRuns > lostPolicy.maxRetries()) {
                            turn.error =
                                    "Repeated ownership loss without completed execution progress";
                            turn.recovery =
                                    new RecoveryView(
                                            lostPolicy.maxRetries() + 1,
                                            lostPolicy,
                                            false,
                                            null,
                                            turn.error);
                            turn.revision++;
                            append(
                                    s,
                                    turn,
                                    new EventInput(
                                            "lost-limit:" + turn.id + ":" + turn.epoch,
                                            "turn.recovery",
                                            DurableJson.value(turn.recovery)));
                        }
                    }
                    records.abandon(now, true);
                    turn.owner = owner;
                    turn.epoch = ++s.thread.epoch;
                    turn.expiresAt = Math.addExact(now, ttl);
                    if (turn.invocationWorkspaceVersion == null)
                        turn.invocationWorkspaceVersion = resourceVersion(s);
                    if (turn.status == TurnStatus.QUEUED) {
                        turn.status = TurnStatus.RUNNING;
                        append(
                                s,
                                turn,
                                new EventInput(
                                        "started:" + turn.id,
                                        "turn.started",
                                        DurableJson.value(Map.of())));
                    }
                    return claimed(s, turn, key, now, ClaimStatus.ACQUIRED, eligibleAt);
                },
                (state, outcome) -> outcome);
    }

    private static ClaimOutcome claimed(
            State state,
            TurnData turn,
            ThreadKey key,
            long now,
            ClaimStatus status,
            Long eligibleAt) {
        return new ClaimOutcome(
                status,
                new Lease(key, turn.id, turn.owner, turn.epoch, turn.expiresAt),
                eligibleAt == null ? null : Math.max(0, now - eligibleAt),
                new ClaimPosition(now, journalHead(state), resourceVersion(state)));
    }

    @Override
    public void renew(Lease lease, Duration duration) {
        renewControl(lease, duration);
    }

    @Override
    public LeaseControl leaseControl(Lease lease) {
        return inspect(
                lease.thread(), (s, now) -> leaseControl(owned(s, lease, now), now, s.sequence));
    }

    @Override
    public TurnInputs pendingInputs(Lease lease) {
        return inspect(
                lease.thread(),
                (state, now) -> {
                    var turn = owned(state, lease, now);
                    var control = leaseControl(turn, now, state.sequence);
                    if (turn.pendingInputs.isEmpty()) return new TurnInputs(control, List.of());
                    String prefix = turnDetailPrefix(turn.id) + "signal:";
                    state.tx.prefetch(
                            turn.pendingInputs.stream()
                                    .map(id -> TransactionMap.partKey(prefix, id))
                                    .toList());
                    var inputs = turn.pendingInputs.stream().map(turn.signals::get).toList();
                    if (!turn.jobWaitRegistered
                            || inputs.stream()
                                    .noneMatch(
                                            input ->
                                                    BackgroundCompletion.SIGNAL_KEY.equals(
                                                            input.key())))
                        return new TurnInputs(control, inputs);
                    // A native reasoning boundary may read inputs before checkpointing normalized
                    // tool results. Keep these notices pending for recovery, but let the wait
                    // supply the result when both would enter the same model request.
                    var waited =
                            turn.tools.values().stream()
                                    .filter(TransactionalSessionBackend::hasTerminalJobWaitResult)
                                    .map(tool -> backgroundInputId(tool.jobWait.childTurnId()))
                                    .collect(Collectors.toSet());
                    return new TurnInputs(
                            control,
                            inputs.stream()
                                    .filter(
                                            input ->
                                                    !BackgroundCompletion.SIGNAL_KEY.equals(
                                                                    input.key())
                                                            || !waited.contains(input.id()))
                                    .toList());
                });
    }

    @Override
    public LeaseControl renewControl(Lease lease, Duration duration) {
        long ttl = positive(duration);
        return change(
                lease.thread(),
                (s, n) -> {
                    TurnData turn = owned(s, lease, n);
                    turn.expiresAt = Math.max(turn.expiresAt, Math.addExact(n, ttl));
                    // Only the head can have an owner. Its lease already identifies the
                    // work to re-index, including when cancel or pause has been requested.
                    scheduleThread(s, turn, turn.expiresAt);
                    s.scheduleUnchanged = true;
                    return leaseControl(turn, n, s.sequence);
                });
    }

    private static LeaseControl leaseControl(TurnData turn, long now, long sequence) {
        return new LeaseControl(
                turn.status, turn.cancel, turn.revision, turn.expiresAt, now, sequence);
    }

    @Override
    public void release(Lease lease, Duration delay) {
        releaseUpdate(lease, delay);
    }

    @Override
    public DispatchSchedule releaseUpdate(Lease lease, Duration delay) {
        if (delay.isNegative()) throw error(DurableException.Code.INVALID, "Negative delay");
        return changeAndRead(
                lease.thread(),
                (s, n) -> {
                    TurnData r = owned(s, lease, n);
                    if (r.status == TurnStatus.PAUSING) {
                        completePause(s, r, n, false);
                        return null;
                    }
                    invocations(s, r).abandon(n, false);
                    r.consecutiveLostRuns = 0;
                    r.owner = null;
                    r.expiresAt = 0;
                    r.nextAttemptAt = Math.max(r.nextAttemptAt, Math.addExact(n, delay.toMillis()));
                    return null;
                },
                (state, ignored) -> dispatchSchedule(state, state.tx.now()));
    }

    public record FailureReceipt(String digest, RecoveryView recovery) {}

    @Override
    public RecoveryView recordFailure(Lease lease, Failure failure) {
        DurableProtocol.validate("failure", failure);
        String digest = DurableJson.hash(List.of(lease, failure));
        return change(
                lease.thread(),
                (s, now) -> {
                    TurnData turn = requireTurn(s, lease.turnId());
                    String key = "failure:" + DurableJson.hash(List.of(turn.id, lease.epoch()));
                    var stored = s.threadTx.get(key);
                    if (stored != null) {
                        var receipt = DurableJson.convert(stored, FailureReceipt.class);
                        equal(receipt.digest(), digest, "Failure report changed");
                        return receipt.recovery();
                    }
                    owned(s, lease, now);
                    var previous = turn.recovery;
                    turn.failedEpoch = lease.epoch();
                    if (previous == null || previous.retryAllowed()) {
                        var selected = previous == null ? failure.policy() : previous.policy();
                        int count = previous == null ? 1 : previous.failures() + 1;
                        boolean retry = failure.retryable() && count <= selected.maxRetries();
                        turn.recovery =
                                new RecoveryView(
                                        count,
                                        selected,
                                        failure.retryable(),
                                        retry ? Math.addExact(now, selected.delay(count)) : null,
                                        failure.message());
                        turn.error = failure.message();
                        turn.revision++;
                        invocations(s, turn).fail(now);
                        append(
                                s,
                                turn,
                                new EventInput(
                                        "recovery:" + turn.id + ":" + count,
                                        "turn.recovery",
                                        DurableJson.value(turn.recovery)));
                    }
                    if (turn.status == TurnStatus.PAUSING && !turn.cancel) {
                        completePause(s, turn, now, false);
                    } else if (!turn.cancel) {
                        turn.status = TurnStatus.WAITING;
                        // A failed invocation may still have issued tools. Only reconciliation can
                        // settle
                        // those effects; exhausting the retry budget never establishes their
                        // outcome.
                        append(
                                s,
                                turn,
                                new EventInput(
                                        "failure-wait:" + turn.id + ":" + lease.epoch(),
                                        "turn.waiting",
                                        lifecycle(turn)));
                    }
                    // On exhausted recovery, failed reconciliation also backs off without granting
                    // a new
                    // invocation budget. Signals and results cannot reset the persisted retry
                    // counter.
                    turn.nextAttemptAt =
                            turn.cancel
                                    ? 0
                                    : turn.recovery.retryAllowed()
                                            ? turn.recovery.retryAt()
                                            : previous != null && !previous.retryAllowed()
                                                    ? Math.addExact(
                                                            now, previous.policy().maxDelayMillis())
                                                    : now;
                    s.threadTx.put(
                            key, DurableJson.value(new FailureReceipt(digest, turn.recovery)));
                    return turn.recovery;
                });
    }

    @Override
    public Frame frame(Lease lease) {
        var stored =
                inspect(
                        lease.thread(),
                        (state, now) -> storedFrame(state, owned(state, lease, now), now));
        return materializeFrame(lease.session(), stored);
    }

    private static Frame storedFrame(State state, TurnData turn, long now) {
        return new Frame(
                state.thread.definition,
                view(state, turn),
                DurableJson.copy(state.tx.get(inputPart(turn.id))),
                DurableJson.copy(state.threadTx.get("checkpoint")),
                state.thread.checkpointMetadata,
                turn.tools.values().stream().map(ToolData::view).toList(),
                turn.signals.values().stream()
                        .filter(
                                signal ->
                                        !turn.consumed.contains(signal.id())
                                                && !turn.withdrawn.contains(signal.id()))
                        .toList(),
                now,
                journalHead(state),
                resourceVersion(state),
                state.sequence,
                turn.invocationWorkspaceVersion,
                state.thread.delegationPolicy,
                turn.hasToolPhases ? phaseRecords(state, turn) : Map.of());
    }

    private static JournalHead journalHead(State state) {
        return new JournalHead(
                state.thread.journalBranch,
                state.thread.journalPosition,
                state.thread.replayAfter,
                state.thread.journalCommitId);
    }

    private Frame materializeFrame(SessionKey session, Frame stored) {
        return new Frame(
                stored.definition(),
                stored.turn(),
                stored.input(),
                readContent(session, stored.checkpoint()),
                stored.checkpointMetadata(),
                stored.tools(),
                stored.signals(),
                stored.now(),
                stored.journalHead(),
                stored.resourceVersion(),
                stored.controlSequence(),
                stored.invocationWorkspaceVersion(),
                stored.delegationPolicy(),
                stored.toolPhases());
    }

    @Override
    public CommitReceipt commit(Lease lease, Commit command) {
        return commitUpdate(lease, command).receipt();
    }

    @Override
    public CommitUpdate commitUpdate(Lease lease, Commit command) {
        return commitUpdate(lease, command, Duration.ZERO);
    }

    @Override
    public CommitUpdate commitUpdate(Lease lease, Commit command, Duration publicationGrace) {
        long grace = publicationGrace == null ? 0 : publicationGrace.toMillis();
        if (grace < 0) throw error(DurableException.Code.INVALID, "Negative publication grace");
        DurableProtocol.validate("commit", command);
        String digest = DurableJson.hash(command);
        // External immutable uploads finish before taking the Thread transaction lock.
        var append = command.journal();
        boolean preserveCheckpoint = append != null && append.preserveCheckpoint();
        if (preserveCheckpoint && !command.checkpoint().isNull())
            throw error(DurableException.Code.INVALID, "Cannot preserve and replace a checkpoint");
        JsonNode checkpoint =
                preserveCheckpoint ? null : storeContent(lease.session(), command.checkpoint());
        String checkpointDigest =
                preserveCheckpoint || command.checkpoint().isNull()
                        ? null
                        : DurableJson.hash(command.checkpoint());
        List<JsonNode> journal =
                append == null
                        ? List.of()
                        : append.entries().stream()
                                .map(entry -> storeContent(lease.session(), entry, true))
                                .toList();
        boolean startsModel =
                command.events().stream()
                        .anyMatch(event -> event.type().equals("model.call.started"));
        boolean checkPolicy =
                policy != NO_POLICY
                        && (command.status().terminal()
                                || !command.tools().isEmpty()
                                || command.changes() != null
                                || startsModel);
        String receiptPart =
                TransactionMap.partKey(
                        turnDetailPrefix(lease.turnId()) + "receipt:", command.commitId());
        var parts = new ArrayList<String>();
        parts.add(receiptPart);
        for (var event : command.events()) {
            parts.add(TransactionMap.partKey("event-id:", event.eventId()));
        }
        var invocationParts = new ArrayList<String>();
        InvocationRecords.commitParts(command, invocationParts);
        String threadPrefix = threadDataPrefix(lease.thread());
        for (String part : invocationParts) parts.add(threadPrefix + part);
        String detailPrefix = turnDetailPrefix(lease.turnId());
        for (var tool : command.tools())
            parts.add(
                    TransactionMap.partKey(
                            detailPrefix + "tool:",
                            executionId(lease.thread(), lease.turnId(), tool.callId())));
        for (var application : command.appliedResults())
            parts.add(TransactionMap.partKey(detailPrefix + "tool:", application.executionId()));
        if (append != null)
            for (var application : append.observedResults())
                parts.add(
                        TransactionMap.partKey(detailPrefix + "tool:", application.executionId()));
        for (String signal : command.consumedSignals())
            parts.add(TransactionMap.partKey(detailPrefix + "signal:", signal));
        return commitTransaction(
                lease.thread(),
                "commit." + command.status().name(),
                lease.turnId(),
                (s, now) -> {
                    s.tx.prefetch(parts);
                    var storedReceipt = s.tx.get(receiptPart);
                    if (storedReceipt != null) {
                        var old =
                                DurableJson.convert(
                                        storedReceipt.required("value"), CommitReceipt.class);
                        equal(old.digest(), digest, "Commit content changed");
                        s.scheduleUnchanged = true;
                        return old;
                    }
                    TurnData r = owned(s, lease, now);
                    if (startsModel && (r.cancel || r.status == TurnStatus.PAUSING))
                        throw error(
                                DurableException.Code.FENCED, "Turn stopped before model start");
                    boolean cancellationRepair = r.cancel && nativeCancellationRepair(r, command);
                    if (r.cancel && command.status() != TurnStatus.CANCELLED && !cancellationRepair)
                        throw error(DurableException.Code.FENCED, "Invocation cancelled");
                    boolean appendOnly =
                            append != null
                                    && !append.entries().isEmpty()
                                    && command.status() == TurnStatus.RUNNING
                                    && command.tools().isEmpty()
                                    && command.changes() == null
                                    && command.consumedSignals().isEmpty()
                                    && command.appliedResults().isEmpty()
                                    && append.observedResults().isEmpty();
                    if (!appendOnly
                            && r.revision != command.expectedRevision()
                            && !(append != null
                                    && !command.status().terminal()
                                    && r.status == TurnStatus.PAUSING
                                    && r.pauseRevision == r.revision
                                    && r.revision - 1 == command.expectedRevision()))
                        throw error(DurableException.Code.CONFLICT, "Revision changed");
                    if (append != null && append.expectedPosition() != s.thread.journalPosition)
                        throw error(
                                DurableException.Code.CONFLICT, "Native journal position changed");
                    if (checkPolicy) policy.check(s.tx, s.thread.definition, lease, command);
                    validatePhaseOperations(s, r, command);
                    var applications = checkpointApplications(r, command);
                    if (append != null) {
                        for (var entry : journal)
                            s.threadTx.put(
                                    "journal:"
                                            + s.thread.journalBranch
                                            + ":"
                                            + positionKey(++s.thread.journalPosition),
                                    entry);
                        if (!journal.isEmpty()) s.thread.journalCommitId = command.commitId();
                    }
                    var effectPositions = new ArrayList<RunStepRef>();
                    if (command.steps().stream()
                            .anyMatch(step -> step.status() == DurableTypes.StepStatus.COMPLETED))
                        r.consecutiveLostRuns = 0;
                    for (var call : command.tools())
                        if (!r.tools.containsKey(executionId(lease.thread(), r.id, call.callId())))
                            effectPositions.add(call.origin());
                    for (var application : applications)
                        if (!requireTool(r, application.executionId()).applied)
                            effectPositions.add(application.appliedAt());
                    var suspendedEnd = new ArrayList<EventInput>(1);
                    invocations(
                                    s,
                                    r,
                                    event -> {
                                        if ("run.ended".equals(event.type())
                                                && "suspended"
                                                        .equals(
                                                                event.data()
                                                                        .path("outcome")
                                                                        .asText()))
                                            suspendedEnd.add(event);
                                        else append(s, r, event);
                                    })
                            .commit(
                                    command.run(),
                                    command.steps(),
                                    command.events().stream()
                                            .filter(
                                                    event ->
                                                            event.type().startsWith("model.")
                                                                    && !s.eventDigests.containsKey(
                                                                            event.eventId()))
                                            .distinct()
                                            .toList(),
                                    effectPositions,
                                    now);
                    if (command.checkpoint().isNull()
                            && applications.stream()
                                    .anyMatch(
                                            application ->
                                                    !phaseApplication(r, command, application)))
                        throw error(
                                DurableException.Code.INVALID,
                                "Result application requires a native checkpoint");
                    if (command.changes() != null) applyPhaseChanges(s, r, command);
                    for (ToolCall call : command.tools()) {
                        String id = executionId(lease.thread(), r.id, call.callId());
                        ToolData previous = r.tools.get(id);
                        if (previous != null) {
                            equal(
                                    DurableJson.hash(previous.request.call()),
                                    DurableJson.hash(call),
                                    "Tool intent changed");
                            continue;
                        }
                        if (r.cancel)
                            throw error(
                                    DurableException.Code.CONFLICT,
                                    "Cannot add tools after cancellation");
                        ToolData tool = new ToolData();
                        tool.request = new ExecutionRequest(id, lease.thread(), r.id, call);
                        r.tools.put(id, tool);
                        r.hasTools = true;
                        r.pendingToolResults++;
                        r.unappliedToolResults++;
                        s.executions.write(id, r.id);
                        var publicRequest = (ObjectNode) DurableJson.value(tool.request);
                        publicRequest.withObject("/call").remove("delegationContext");
                        append(
                                s,
                                r,
                                toolEvent(
                                        "requested:" + id,
                                        "tool.requested",
                                        publicRequest,
                                        call.origin()));
                    }
                    for (var application : applications) {
                        String id = application.executionId();
                        ToolData tool = requireTool(r, id);
                        if (!tool.result.state().terminal())
                            throw error(
                                    DurableException.Code.INVALID,
                                    "Unsettled result cannot be applied");
                        if (tool.applied
                                && !Objects.equals(tool.appliedAt, application.appliedAt()))
                            throw error(
                                    DurableException.Code.CONFLICT,
                                    "Result application position changed");
                        if (!tool.applied) {
                            tool.applied = true;
                            r.unappliedToolResults--;
                            tool.appliedAt = application.appliedAt();
                            if (hasTerminalJobWaitResult(tool)) {
                                consumeBackgroundInput(
                                        s, r, backgroundInputId(tool.jobWait.childTurnId()));
                            }
                            append(
                                    s,
                                    r,
                                    toolEvent(
                                            "applied:" + id,
                                            "tool.result.applied",
                                            DurableJson.value(
                                                    Map.of(
                                                            "executionId",
                                                            id,
                                                            "callId",
                                                            tool.request.call().callId(),
                                                            "appliedAt",
                                                            DurableJson.value(
                                                                    application.appliedAt()))),
                                            application.appliedAt()));
                        }
                    }
                    for (String id : command.consumedSignals()) {
                        if (r.withdrawn.contains(id))
                            throw error(DurableException.Code.CONFLICT, "Input was withdrawn");
                        if (!r.signals.containsKey(id))
                            throw error(DurableException.Code.INVALID, "Unknown signal");
                        if (!r.consumed.contains(id)) {
                            r.consumed.add(id);
                            r.pendingInputs.remove(id);
                            consumeBackgroundInput(s, r, id);
                            append(
                                    s,
                                    r,
                                    new EventInput(
                                            signalEventId("signal-applied", r.id, id),
                                            "signal.applied",
                                            DurableJson.value(
                                                    Map.of(
                                                            "id",
                                                            DurableJson.hash(List.of(r.id, id)),
                                                            "turnId",
                                                            r.id,
                                                            "signalId",
                                                            id,
                                                            "status",
                                                            "applied"))));
                            appendApprovalApplied(s, r, r.signals.get(id));
                        }
                    }
                    TurnStatus next = command.status();
                    if (next.terminal()) s.dispatchReason = TurnDispatch.Reason.NEXT_HEAD;
                    if (r.failedEpoch == lease.epoch()
                            && (!command.tools().isEmpty() || next == TurnStatus.SUCCEEDED))
                        throw error(
                                DurableException.Code.CONFLICT,
                                "Failed ownership must be released before another invocation");
                    if (next == TurnStatus.SUCCEEDED
                            && r.recovery != null
                            && !r.recovery.retryAllowed()
                            && !r.cancel)
                        throw error(DurableException.Code.CONFLICT, "Recovery has stopped");
                    if (next == TurnStatus.PAUSED && r.status != TurnStatus.PAUSING && !r.cancel)
                        throw error(DurableException.Code.CONFLICT, "Pause was not requested");
                    if (r.status == TurnStatus.PAUSING && !r.cancel) {
                        if (next.terminal())
                            throw error(
                                    DurableException.Code.CONFLICT, "Pause must be acknowledged");
                        next = next == TurnStatus.RUNNING ? TurnStatus.PAUSING : TurnStatus.PAUSED;
                    }
                    if (r.recovery != null
                            && !r.recovery.retryAllowed()
                            && !r.cancel
                            && r.status != TurnStatus.PAUSING
                            && !next.terminal()) next = TurnStatus.WAITING;
                    if (next == TurnStatus.SUCCEEDED && !r.cancel && !r.pendingInputs.isEmpty())
                        throw error(
                                DurableException.Code.CONFLICT,
                                "Accepted input must be applied before task completion");
                    if (next.terminal() && r.pendingToolResults != 0)
                        throw error(
                                DurableException.Code.INVALID,
                                "External operations are not settled");
                    if (next == TurnStatus.SUCCEEDED && r.unappliedToolResults != 0)
                        throw error(DurableException.Code.INVALID, "Results have not been applied");
                    if (next == TurnStatus.WAITING
                            && command.waiting() == null
                            && r.recovery == null
                            && r.unappliedToolResults == 0)
                        throw error(
                                DurableException.Code.INVALID,
                                "Waiting requires a condition or unapplied tool");
                    if (!preserveCheckpoint
                            && s.thread.checkpointMetadata != null
                            && command.checkpoint().isNull())
                        throw error(DurableException.Code.INVALID, "Cannot discard native state");
                    if (!preserveCheckpoint
                            && !command.checkpoint().isNull()
                            && (s.thread.checkpointMetadata == null
                                    || s.thread.checkpointResourcePosition
                                            != s.thread.resourcePosition
                                    || !s.thread
                                            .checkpointMetadata
                                            .digest()
                                            .equals(checkpointDigest))) {
                        s.thread.checkpointMetadata =
                                new CheckpointMetadata(
                                        "1",
                                        s.thread.definition.harness(),
                                        s.thread.definition.definitionVersion(),
                                        s.thread.definition.stateVersion(),
                                        Long.toString(++s.thread.checkpointPosition),
                                        checkpointDigest);
                        s.thread.checkpointResourcePosition = s.thread.resourcePosition;
                        s.thread.checkpointJournalAnchor =
                                append == null ? 0 : append.checkpointJournalPosition();
                        s.threadTx.put("checkpoint", checkpoint);
                        s.threadTx.put(
                                "checkpoint-history:" + positionKey(s.thread.checkpointPosition),
                                DurableJson.value(
                                        new CheckpointRecord(
                                                s.thread.checkpointMetadata,
                                                checkpoint,
                                                s.thread.journalBranch,
                                                s.thread.journalPosition,
                                                s.thread.resourcePosition,
                                                s.thread.checkpointJournalAnchor)));
                    }
                    TurnStatus previousStatus = r.status;
                    r.revision++;
                    if (!cancellationRepair
                            || command.journal() == null
                            || !command.consumedSignals().isEmpty()) r.waiting = command.waiting();
                    if (r.cancel)
                        next = next.terminal() ? TurnStatus.CANCELLED : TurnStatus.CANCELLING;
                    r.output = DurableJson.copy(r.cancel ? null : command.output());
                    r.error = r.cancel ? null : command.error();
                    r.status = next;
                    // A live owner sets the ready deadline to its lease expiry, irrespective
                    // of changes to its execution facts. State transitions schedule separately.
                    s.scheduleUnchanged =
                            (next == TurnStatus.RUNNING
                                            || next == TurnStatus.PAUSING
                                            || next == TurnStatus.CANCELLING)
                                    && s.thread.dispatchReadyAt == r.expiresAt
                                    && s.thread.dispatchLeaseEpoch == lease.epoch()
                                    && s.thread.dispatch != null
                                    && s.thread.dispatch.turnId().equals(r.id);
                    for (EventInput event : command.events()) {
                        if (event.type().startsWith("session.")
                                || event.type().startsWith("thread.")
                                || event.type().startsWith("turns.")
                                || event.type().equals("confirmation.applied"))
                            throw error(
                                    DurableException.Code.INVALID,
                                    "Resource events belong to lifecycle operations");
                        if (event.type().startsWith("run.") || event.type().startsWith("step."))
                            throw error(
                                    DurableException.Code.INVALID,
                                    "Execution events require structured facts");
                        append(s, r, event);
                    }
                    // The Run and its requests can arrive in the same native journal batch.
                    // Publish the suspended end only after those requests have been projected.
                    for (var event : suspendedEnd) append(s, r, withRunInterrupts(s, r, event));
                    if (previousStatus == TurnStatus.WAITING && next == TurnStatus.RUNNING)
                        append(
                                s,
                                r,
                                new EventInput(
                                        "resumed:" + r.id + ":" + r.revision,
                                        "turn.resumed",
                                        DurableJson.value(
                                                Map.of(
                                                        "revision",
                                                        r.revision,
                                                        "attempt",
                                                        r.epoch))));
                    if (next.terminal() && s.thread.checkpointMetadata != null) {
                        if (next == TurnStatus.SUCCEEDED && s.thread.checkpointJournalAnchor > 0)
                            s.thread.replayAfter = s.thread.checkpointJournalAnchor - 1;
                        sealCheckpoint(s, s.thread.checkpointPosition);
                    }
                    if (next.terminal()
                            || next == TurnStatus.WAITING
                            || next == TurnStatus.PAUSED) {
                        if (command.run() == null
                                || !command.run().status().terminal()
                                || !command.run().runId().equals(r.lastRunId))
                            invocations(s, r).abandon(now, false);
                        r.owner = null;
                        r.expiresAt = 0;
                        append(
                                s,
                                r,
                                new EventInput(
                                        "state:" + r.id + ":" + r.revision,
                                        "turn." + next.name().toLowerCase(Locale.ROOT),
                                        lifecycle(r)));
                    }
                    if (next.terminal()) closePendingInteractions(s, r);
                    if (next == TurnStatus.CANCELLED) settleActiveCancellations(s, r);
                    if (next == TurnStatus.FAILED && r.backgroundWakeup) {
                        for (String id : r.wakeupInputs) {
                            if (s.thread.backgroundInputs.containsKey(id)
                                    && s.thread.retriedBackgroundInputs.add(id))
                                s.thread.backgroundInputs.put(id, true);
                        }
                    }
                    if (next.terminal()) {
                        s.handoffPublicationGrace = grace;
                        stageThreadResult(s, r);
                    }
                    CommitReceipt receipt =
                            new CommitReceipt(
                                    command.commitId(),
                                    digest,
                                    r.revision,
                                    cursor(s, s.sequence),
                                    r.owner == null);
                    r.receipts.put(command.commitId(), receipt);
                    return receipt;
                },
                (state, receipt) ->
                        new CommitUpdate(
                                receipt,
                                state.firstHandoffPublication
                                        ? new DispatchSchedule(
                                                state.thread.dispatch,
                                                0,
                                                state.thread.dispatchPublicationAt)
                                        : state.scheduleUnchanged
                                                ? null
                                                : dispatchSchedule(state, state.tx.now()),
                                state.delivery,
                                state.firstHandoffPublication));
    }

    private static TransactionMap<ToolPhase> phaseRecords(State state, TurnData turn) {
        return new TransactionMap<>(
                state.tx, turnDetailPrefix(turn.id) + "phase:", ToolPhase.class);
    }

    private static String stateKey(String name) {
        return TransactionMap.partKey("business-state:", DurableJson.text(name, "state name"));
    }

    @Override
    public ThreadState.Stored threadState(ThreadKey key, String name) {
        return inspect(
                key,
                (s, now) ->
                        DurableJson.convert(
                                s.threadTx.get(stateKey(name)), ThreadState.Stored.class));
    }

    private static boolean phaseApplication(
            TurnData turn, Commit command, AppliedResult application) {
        var owner = requireTool(turn, application.executionId()).request.call().parentCallId();
        return owner != null
                && command.changes() != null
                && command.changes().tools().containsKey(owner);
    }

    private static void validatePhaseOperations(State s, TurnData turn, Commit command) {
        var changes = command.changes();
        Map<String, ToolPhase> phases = changes == null ? Map.of() : changes.tools();
        var intents = new LinkedHashMap<String, String>();
        for (var call : command.tools()) {
            if (call.parentCallId() == null) continue;
            String id = executionId(s.thread.definition.key(), turn.id, call.callId());
            if (!phases.containsKey(call.parentCallId())
                    || intents.putIfAbsent(call.parentCallId(), id) != null)
                throw error(
                        DurableException.Code.INVALID,
                        "Expected one operation for its parent phase");
        }
        var applied = new LinkedHashMap<String, String>();
        for (var result : command.appliedResults()) {
            String owner = requireTool(turn, result.executionId()).request.call().parentCallId();
            if (owner == null) continue;
            if (!phases.containsKey(owner)
                    || applied.putIfAbsent(owner, result.executionId()) != null)
                throw error(
                        DurableException.Code.INVALID,
                        "Expected a phase decision for the applied operation");
        }
        if (phases.isEmpty()) return;
        var records = phaseRecords(s, turn);
        for (var update : phases.entrySet()) {
            String owner = update.getKey();
            var previous = records.get(owner);
            if (!Objects.equals(
                    applied.get(owner), previous == null ? null : previous.executionId()))
                throw error(
                        DurableException.Code.INVALID, "Previous phase execution must be applied");
            if (!Objects.equals(intents.get(owner), update.getValue().executionId()))
                throw error(DurableException.Code.INVALID, "Missing execution intent for phase");
        }
    }

    private static void applyPhaseChanges(State s, TurnData turn, Commit command) {
        var changes = command.changes();
        if (!changes.tools().isEmpty()) {
            var records = phaseRecords(s, turn);
            for (var entry : changes.tools().entrySet()) {
                var previous = records.get(entry.getKey());
                var next = entry.getValue();
                if (previous != null
                        && (!previous.binding().equals(next.binding())
                                || previous.result() != null))
                    throw error(
                            DurableException.Code.CONFLICT,
                            "Tool phase binding changed or result already committed");
                records.put(entry.getKey(), next);
            }
            s.details.add(records);
            turn.hasToolPhases = true;
        }
        for (var write : changes.state()) {
            var key = stateKey(write.name());
            var old = DurableJson.convert(s.threadTx.get(key), ThreadState.Stored.class);
            if (old != null && !old.version().equals(write.version()))
                throw error(
                        DurableException.Code.INCOMPATIBLE,
                        "State definition changed: " + write.name());
            if ((old == null ? 0 : old.revision()) != write.expectedRevision())
                throw error(
                        DurableException.Code.CONFLICT, "State revision changed: " + write.name());
            var revision = Math.incrementExact(write.expectedRevision());
            s.threadTx.put(
                    key,
                    DurableJson.value(
                            new ThreadState.Stored(write.version(), revision, write.value())));
            append(
                    s,
                    turn,
                    new EventInput(
                            "state:"
                                    + DurableJson.hash(
                                            List.of(turn.id, command.commitId(), write.name())),
                            "x.state.changed",
                            DurableJson.value(
                                    Map.of(
                                            "name",
                                            write.name(),
                                            "version",
                                            write.version(),
                                            "revision",
                                            revision))));
        }
    }

    private static List<AppliedResult> checkpointApplications(TurnData turn, Commit command) {
        if (!turn.hasTools
                || command.journal() == null
                || command.journal().observedResults().isEmpty()) return command.appliedResults();
        var applications = new LinkedHashMap<String, AppliedResult>();
        for (var result : command.appliedResults()) applications.put(result.executionId(), result);
        for (var result : command.journal().observedResults()) {
            var tool = turn.tools.get(result.executionId());
            if (tool != null && !tool.applied)
                applications.putIfAbsent(result.executionId(), result);
        }
        return List.copyOf(applications.values());
    }

    @Override
    public List<JsonNode> journal(Lease lease, long after, int limit) {
        limit(limit);
        List<JsonNode> stored =
                inspect(
                        lease.thread(),
                        (s, now) -> {
                            owned(s, lease, now);
                            if (after < 0 || after > s.thread.journalPosition)
                                throw error(
                                        DurableException.Code.INVALID,
                                        "Invalid native journal position");
                            if (after == s.thread.journalPosition) return List.of();
                            String prefix = "journal:" + s.thread.journalBranch + ":";
                            int expected = (int) Math.min(limit, s.thread.journalPosition - after);
                            var entries =
                                    s.threadTx.parts(prefix, prefix + positionKey(after), expected);
                            if (entries.size() != expected)
                                throw error(
                                        DurableException.Code.CONFLICT,
                                        "Native journal is discontinuous");
                            return entries.stream().map(RecordStore.Part::value).toList();
                        });
        return stored.stream().map(entry -> readContent(lease.session(), entry)).toList();
    }

    @Override
    public List<JsonNode> replayJournal(Lease lease, JournalHead head, long after, int limit) {
        limit(limit);
        if (after < head.replayAfter() || after > head.position())
            throw error(DurableException.Code.INVALID, "Invalid captured journal position");
        int expected = (int) Math.min(limit, head.position() - after);
        if (expected == 0) return List.of();
        String prefix = threadDataPrefix(lease.thread()) + "journal:" + head.branch() + ":";
        var entries =
                store.readParts(
                        lease.thread().storageKey(), prefix, prefix + positionKey(after), expected);
        if (entries.size() != expected)
            throw error(DurableException.Code.CONFLICT, "Native journal is discontinuous");
        return entries.stream().map(entry -> readContent(lease.session(), entry.value())).toList();
    }

    @Override
    public Optional<CommitReceipt> receipt(ThreadKey key, String turnId, String commitId) {
        return inspect(
                key, (s, n) -> Optional.ofNullable(requireTurn(s, turnId).receipts.get(commitId)));
    }

    @Override
    public ToolExecution execution(ThreadKey key, String id) {
        return inspect(
                key,
                (state, now) -> {
                    String turn = state.executions.get(id);
                    if (turn == null)
                        throw error(DurableException.Code.NOT_FOUND, "Execution not found");
                    return requireTool(requireTurn(state, turn), id).view();
                });
    }

    private static ToolData delegationParent(State state, ExecutionRequest parent) {
        var tool = requireTool(requireTurn(state, parent.turnId()), parent.executionId());
        equal(
                DurableJson.hash(tool.request),
                DurableJson.hash(parent),
                "Delegation parent changed");
        return tool;
    }

    @Override
    public Optional<DelegationView> delegation(ExecutionRequest parent) {
        return inspect(
                parent.thread(),
                (state, now) -> {
                    var tool = delegationParent(state, parent);
                    return Optional.ofNullable(tool.delegation).map(value -> value.view(parent));
                });
    }

    @Override
    public DelegationView delegate(ExecutionRequest parent, DelegationTarget target) {
        DurableProtocol.validate("delegationTarget", target);
        var child = target.child().key();
        if (!parent.session().equals(child.session()) || parent.thread().equals(child))
            throw error(
                    DurableException.Code.INVALID,
                    "Turn "
                            + parent.turnId()
                            + " cannot delegate to Thread "
                            + child.threadId()
                            + " outside its Session or on its own queue");
        if (target.detached() && !DelegationExecutor.childThread(parent).equals(child))
            throw error(DurableException.Code.INVALID, "Job requires its dedicated child Thread");
        return change(
                parent.session(),
                (catalogue, now) -> {
                    var state = relatedThread(catalogue, parent.thread());
                    var tool = delegationParent(state, parent);
                    if (tool.delegation != null) {
                        if (tool.delegation.target != null)
                            equal(
                                    DurableJson.hash(tool.delegation.target),
                                    DurableJson.hash(target),
                                    "Delegation target changed");
                        return tool.delegation.view(parent);
                    }
                    var turn = requireTurn(state, parent.turnId());
                    if (turn.cancel || tool.result.state() == ExecutionState.CANCELLED) {
                        var cancelled = cancelDelegation(catalogue, state, turn, tool, null);
                        save(state);
                        return cancelled;
                    }
                    if (!tool.attempted || turn.status.terminal() || tool.result.state().terminal())
                        throw error(
                                DurableException.Code.CONFLICT,
                                "Delegation has not been dispatched or has ended");
                    String requestId =
                            "delegation:"
                                    + DurableJson.hash(
                                            List.of(parent.thread(), parent.executionId()));
                    if (state.admissions.containsKey(requestId))
                        throw error(
                                DurableException.Code.CONFLICT,
                                "Delegation admission identity is already in use");
                    if (target.detached() || DelegationExecutor.childThread(parent).equals(child)) {
                        if (catalogue.threads.containsKey(child.threadId()))
                            throw error(
                                    DurableException.Code.CONFLICT,
                                    "Dedicated child Thread already exists");
                    } else rejectDelegationCycle(catalogue, parent.thread(), child);
                    var childState = openThread(catalogue, target.child());
                    if (target.policy() != null) {
                        if (childState.thread.delegationPolicy != null
                                && !childState.thread.delegationPolicy.equals(target.policy()))
                            throw error(
                                    DurableException.Code.CONFLICT, "Delegation policy changed");
                        childState.thread.delegationPolicy = target.policy();
                    }
                    var receipt = submit(childState, child, requestId, target.input());
                    var childTurn = requireTurn(childState, receipt.turnId());
                    childTurn.parent =
                            new DelegationParent(
                                    parent.thread(),
                                    parent.turnId(),
                                    parent.executionId(),
                                    parent.call().origin());
                    append(
                            childState,
                            childTurn,
                            new EventInput(
                                    "delegation-parent:" + parent.executionId(),
                                    "turn.delegated",
                                    DurableJson.value(childTurn.parent)));
                    var data = new DelegationData();
                    data.target = target;
                    data.child = new DelegationLink(child, receipt.turnId());
                    tool.delegation = data;
                    if (!target.detached()) {
                        // The child outbox commits the final result directly to this parent.
                        tool.eventDriven = true;
                        turn.eventDrivenTools = true;
                    } else {
                        childState.thread.jobLatestTurnId = childTurn.id;
                        state.tx.put("job:" + parent.executionId(), DurableJson.value(data.child));
                    }
                    save(childState);
                    append(
                            state,
                            turn,
                            toolEvent(
                                    "delegated:" + parent.executionId(),
                                    "tool.delegated",
                                    DurableJson.value(
                                            Map.of(
                                                    "executionId",
                                                    parent.executionId(),
                                                    "callId",
                                                    parent.call().callId(),
                                                    "child",
                                                    data.child)),
                                    parent.call().origin()));
                    save(state);
                    return data.view(parent);
                });
    }

    @Override
    public JobView job(ThreadKey owner, String jobId, String turnId) {
        DurableJson.text(jobId, "jobId");
        var child = inspect(owner, (state, now) -> jobChild(state, jobId));
        return inspect(
                child.thread(),
                (state, now) -> jobView(state, jobId, jobTurn(state, owner, jobId, turnId), true));
    }

    private static DelegationLink jobChild(State state, String jobId) {
        var value = state.tx.get("job:" + jobId);
        if (value == null) throw error(DurableException.Code.NOT_FOUND, "Job not found");
        return DurableJson.convert(value, DelegationLink.class);
    }

    private static boolean belongsToJob(TurnData turn, ThreadKey owner, String jobId) {
        return turn != null
                && turn.parent != null
                && turn.parent.thread().equals(owner)
                && turn.parent.executionId().equals(jobId);
    }

    private static TurnData jobTurn(State state, ThreadKey owner, String jobId, String turnId) {
        var turn = requireTurn(state, turnId == null ? state.thread.jobLatestTurnId : turnId);
        if (!belongsToJob(turn, owner, jobId))
            throw error(DurableException.Code.NOT_FOUND, "Job Turn not found");
        return turn;
    }

    private static JobView jobView(State state, String jobId, TurnData child, boolean detail) {
        var key = state.thread.definition.key();
        return new JobView(
                jobId,
                new DelegationLink(key, child.id),
                child.status,
                detail ? child.output : null,
                detail ? child.error : null,
                child.waiting,
                detail ? List.copyOf(child.pendingInteractions) : List.of(),
                child.remoteJobProgress);
    }

    @Override
    public JobPage jobs(ThreadKey owner, TurnStatus status, String cursor, int count) {
        limit(count);
        String scope = owner.storageKey() + ":jobs:" + status;
        var page =
                inspect(
                        owner,
                        (state, now) -> state.tx.parts("job:", pagePosition(cursor, scope), count));
        var items = new ArrayList<JobView>();
        for (var entry : page) {
            String jobId = entry.key().substring("job:".length());
            var child = DurableJson.convert(entry.value(), DelegationLink.class);
            var view =
                    inspect(
                            child.thread(),
                            (state, now) ->
                                    jobView(
                                            state,
                                            jobId,
                                            jobTurn(state, owner, jobId, null),
                                            false));
            if (status == null || status == view.status()) items.add(view);
        }
        return new JobPage(
                List.copyOf(items),
                page.size() == count ? pageCursor(scope, page.get(page.size() - 1).key()) : null);
    }

    @Override
    public JobCommandReceipt commandJob(ThreadKey owner, JobCommand command) {
        var child = inspect(owner, (state, now) -> jobChild(state, command.jobId()));
        String identity = "job-command:" + DurableJson.hash(command.requestId());
        String digest = DurableJson.hash(command);
        return change(
                child.thread(),
                (state, now) -> {
                    var previous = state.tx.get(identity);
                    if (previous != null) {
                        var recorded = DurableJson.convert(previous, RecordedJobCommand.class);
                        equal(recorded.digest(), digest, "Job command identity/content changed");
                        state.scheduleUnchanged = true;
                        return recorded.receipt();
                    }
                    var target = jobTurn(state, owner, command.jobId(), command.turnId());
                    switch (command.action()) {
                        case CANCEL -> {
                            var active = current(state);
                            if (command.turnId() == null
                                    && belongsToJob(active, owner, command.jobId()))
                                target = active;
                            cancel(state, target.id, identity);
                            state.dispatchReason = TurnDispatch.Reason.CONTROL;
                        }
                        case STEER -> {
                            if (target.cancel
                                    || target.status.terminal()
                                    || target.epoch == 0
                                    || current(state) != target)
                                throw error(
                                        DurableException.Code.CONFLICT, "Job Turn is not active");
                            var input = DurableJson.value(command.input());
                            DurableProtocol.validate("input", input);
                            requireSupplementalInputs(target);
                            acceptInput(state, target, identity, "steer", input);
                            state.dispatchReason = TurnDispatch.Reason.STEER;
                        }
                        case ENQUEUE, INTERRUPT -> {
                            if (command.action() == JobAction.INTERRUPT) {
                                if (target.cancel
                                        || target.status.terminal()
                                        || current(state) != target)
                                    throw error(
                                            DurableException.Code.CONFLICT,
                                            "Job Turn is not active");
                                cancel(state, target.id, identity);
                            }
                            var parent = target.parent;
                            var receipt =
                                    submit(
                                            state,
                                            child.thread(),
                                            identity,
                                            DurableJson.value(command.input()));
                            target = requireTurn(state, receipt.turnId());
                            target.parent = parent;
                            state.thread.jobLatestTurnId = target.id;
                            append(
                                    state,
                                    target,
                                    new EventInput(
                                            "delegation-parent:" + target.id,
                                            "turn.delegated",
                                            DurableJson.value(parent)));
                            if (command.action() == JobAction.INTERRUPT)
                                state.dispatchReason = TurnDispatch.Reason.CONTROL;
                        }
                    }
                    var receipt =
                            new JobCommandReceipt(
                                    command.jobId(),
                                    new DelegationLink(child.thread(), target.id),
                                    command.action());
                    state.tx.put(
                            identity, DurableJson.value(new RecordedJobCommand(digest, receipt)));
                    return receipt;
                });
    }

    @Override
    public ExecutionResult awaitJob(ExecutionRequest waiter, String jobId, long timeoutMillis) {
        DurableJson.text(jobId, "jobId");
        return change(
                waiter.session(),
                (catalogue, now) -> {
                    var state = relatedThread(catalogue, waiter.thread());
                    var turn = requireTurn(state, waiter.turnId());
                    var tool = delegationParent(state, waiter);
                    if (tool.result.state().terminal()) return tool.result;
                    if (!tool.attempted)
                        throw error(
                                DurableException.Code.CONFLICT, "Job wait has not been dispatched");
                    var arguments = tool.request.call().arguments();
                    if (!DelegatedJobExecutor.AWAIT.equals(tool.request.call().name())
                            || !jobId.equals(arguments.path("jobId").asText())
                            || !arguments.path("timeoutMillis").isIntegralNumber()
                            || timeoutMillis != arguments.path("timeoutMillis").asLong()
                            || timeoutMillis <= 0
                            || tool.jobWait == null && timeoutMillis > 9007199254740991L - now)
                        throw error(DurableException.Code.INVALID, "Invalid job wait arguments");
                    var child = jobChild(state, jobId);
                    var wait = tool.jobWait;
                    if (wait != null && wait.outcome() != null) return wait.outcome();
                    if (turn.cancel
                            || turn.status.terminal()
                            || turn.recovery != null && !turn.recovery.retryAllowed())
                        return new ExecutionResult(ExecutionState.CANCELLED, jobId, null, null);
                    long deadline =
                            wait == null ? Math.addExact(now, timeoutMillis) : wait.deadline();
                    String childTurnId =
                            wait == null
                                    ? jobTurn(
                                                    relatedThread(catalogue, child.thread()),
                                                    waiter.thread(),
                                                    jobId,
                                                    null)
                                            .id
                                    : wait.childTurnId();
                    var outcome =
                            jobWaitOutcome(
                                    jobId, readThreadResult(state, childTurnId), deadline, now);
                    if (wait == null && outcome == null) {
                        try {
                            rejectDelegationCycle(catalogue, waiter.thread(), child.thread());
                        } catch (DurableException error) {
                            if (error.code() != DurableException.Code.CONFLICT) throw error;
                            return new ExecutionResult(
                                    ExecutionState.FAILED, jobId, null, error.getMessage());
                        }
                    }
                    turn.jobWaitRegistered = true;
                    tool.jobWait = new JobWait(jobId, childTurnId, deadline, outcome);
                    save(state);
                    return outcome == null
                            ? new ExecutionResult(
                                    ExecutionState.RUNNING,
                                    jobId,
                                    DurableJson.value(Map.of("jobId", jobId, "deadline", deadline)),
                                    null)
                            : outcome;
                });
    }

    private static ExecutionResult jobWaitOutcome(
            String jobId, ThreadResult result, long deadline, long now) {
        if (result != null && result.settledAt() < deadline) {
            var child = result.child();
            return new ExecutionResult(
                    resultState(child.status()), jobId, DurableJson.value(child), child.error());
        }
        return now >= deadline
                ? new ExecutionResult(ExecutionState.FAILED, jobId, null, "Job wait timed out")
                : null;
    }

    private static ExecutionState resultState(TurnStatus status) {
        return switch (status) {
            case SUCCEEDED -> ExecutionState.SUCCEEDED;
            case FAILED -> ExecutionState.FAILED;
            case CANCELLED, CONVERTED -> ExecutionState.CANCELLED;
            default -> throw error(DurableException.Code.INVALID, "Expected a terminal child");
        };
    }

    private static boolean hasTerminalJobWaitResult(ToolData tool) {
        return tool.jobWait != null
                && tool.result.equals(tool.jobWait.outcome())
                && !tool.result.result().isNull();
    }

    private static final String THREAD_RESULTS = "durable-thread-results";

    private record ThreadResult(
            ThreadResultDelivery delivery,
            DelegationParent parent,
            JobView child,
            long settledAt) {}

    private static void stageThreadResult(State state, TurnData child) {
        if (child.parent == null) return;
        var delivery =
                new ThreadResultDelivery(
                        state.thread.definition.key(), child.id, child.parent.thread());
        long settledAt = state.tx.now();
        var result =
                new ThreadResult(
                        delivery,
                        child.parent,
                        jobView(state, child.parent.executionId(), child, true),
                        settledAt);
        state.tx.put("thread-result-out:" + child.id, DurableJson.value(result));
        // The committing publisher gets its normal delivery window before orphan repair is due.
        state.tx.schedule(
                THREAD_RESULTS,
                child.id,
                Math.addExact(settledAt, state.handoffPublicationGrace),
                DurableJson.value(delivery));
        state.delivery = delivery;
    }

    private static ThreadResult readThreadResult(State state, String childTurnId) {
        var value = state.tx.get("thread-result-in:" + childTurnId);
        return value == null ? null : DurableJson.convert(value, ThreadResult.class);
    }

    @Override
    public List<ThreadResultDelivery> pendingThreadResults(int limit) {
        limit(limit);
        return store.ready(THREAD_RESULTS, limit).stream()
                .map(work -> DurableJson.convert(work.value(), ThreadResultDelivery.class))
                .toList();
    }

    @Override
    public DispatchSchedule deliverThreadResult(ThreadResultDelivery delivery) {
        var result =
                inspect(
                        delivery.source(),
                        (state, now) -> {
                            var value = state.tx.get("thread-result-out:" + delivery.turnId());
                            return value == null
                                    ? null
                                    : DurableJson.convert(value, ThreadResult.class);
                        });
        if (result == null) return null;
        if (!delivery.equals(result.delivery()))
            throw error(DurableException.Code.CONFLICT, "Child result routing changed");

        var schedule =
                changeAndRead(
                        delivery.target(),
                        (state, now) -> {
                            var parent = result.parent();
                            var turn = requireTurn(state, parent.turnId());
                            var tool = requireTool(turn, parent.executionId());
                            var delegation = tool.delegation;
                            if (delegation == null
                                    || delegation.child == null
                                    || !delegation.child.thread().equals(delivery.source())
                                    || !delegation.target.detached()
                                            && !delegation.child.turnId().equals(delivery.turnId()))
                                throw error(
                                        DurableException.Code.CONFLICT,
                                        "Child result is outside the delegation");
                            var previous = readThreadResult(state, delivery.turnId());
                            if (previous != null) {
                                equal(
                                        DurableJson.hash(previous),
                                        DurableJson.hash(result),
                                        "Child result changed");
                                state.scheduleUnchanged = true;
                                return null;
                            }
                            state.tx.put(
                                    "thread-result-in:" + delivery.turnId(),
                                    DurableJson.value(result));
                            state.scheduleUnchanged = true;
                            if (!tool.delegation.target.detached()
                                    && !tool.result.state().terminal()) {
                                var child = result.child();
                                acceptResult(
                                        state,
                                        turn,
                                        tool,
                                        parent.executionId(),
                                        new ExecutionResult(
                                                resultState(child.status()),
                                                delivery.turnId(),
                                                child.output(),
                                                child.error()));
                                state.scheduleUnchanged = false;
                            } else if (tool.delegation.target.detached()) {
                                stageBackgroundCompletion(
                                        state,
                                        result.child(),
                                        tool.delegation.target.wakeOnCompletion());
                                var waiting = current(state);
                                if (waiting != null
                                        && waiting.jobWaitRegistered
                                        && !waiting.cancel) {
                                    for (var operation : waiting.tools.values()) {
                                        var wait = operation.jobWait;
                                        if (operation.result.state().terminal()
                                                || wait == null
                                                || wait.outcome() != null
                                                || !delivery.turnId().equals(wait.childTurnId()))
                                            continue;
                                        operation.jobWait =
                                                new JobWait(
                                                        wait.jobId(),
                                                        wait.childTurnId(),
                                                        wait.deadline(),
                                                        jobWaitOutcome(
                                                                wait.jobId(),
                                                                result,
                                                                wait.deadline(),
                                                                now));
                                        waiting.nextAttemptAt = 0;
                                        state.dispatchReason = TurnDispatch.Reason.TOOL_RESULT;
                                        state.scheduleUnchanged = false;
                                    }
                                }
                            }
                            return null;
                        },
                        (state, ignored) -> dispatchSchedule(state, state.tx.now()));

        // The inbox commits first. A failure here leaves the outbox eligible for deduplicated
        // retry.
        change(
                delivery.source(),
                (state, now) -> {
                    state.scheduleUnchanged = true;
                    state.tx.put("thread-result-out:" + delivery.turnId(), null);
                    state.tx.schedule(THREAD_RESULTS, delivery.turnId(), -1, null);
                    return null;
                });
        return schedule;
    }

    /** Called under the owning Thread's transaction after deduplicating the terminal result. */
    private static void stageBackgroundCompletion(State state, JobView job, boolean wake) {
        var thread = state.thread;
        if (thread.status != Lifecycle.OPEN || thread.sessionClosed) return;
        String id = backgroundInputId(job.child().turnId());
        if (thread.backgroundInputs.putIfAbsent(id, wake) != null) return;
        state.tx.put(
                "background-input:" + id,
                DurableJson.value(
                        new BackgroundCompletion(
                                job.jobId(), job.child(), job.status(), backgroundSummary(job))));
        var active = current(state);
        if (active != null && !active.cancel) attachBackgroundInputs(state, active);
        if (active == null && wake) state.scheduleUnchanged = false;
    }

    private static String backgroundSummary(JobView job) {
        if (job.error() != null) return truncateSummary(job.error());
        var output = job.output();
        if (output.isTextual()) return truncateSummary(output.textValue());
        for (var block : output.path("content")) {
            var text = block.path("text");
            if ("text".equals(block.path("type").asText()) && text.isTextual())
                return truncateSummary(text.textValue());
        }
        return "";
    }

    private static String truncateSummary(String text) {
        if (text.length() <= BACKGROUND_SUMMARY_LIMIT) return text;
        int end = BACKGROUND_SUMMARY_LIMIT - 1;
        if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end) + "…";
    }

    private static String backgroundInputId(String childTurnId) {
        return "background:" + childTurnId;
    }

    private static void consumeBackgroundInput(State state, TurnData turn, String id) {
        if (state.thread.backgroundInputs.remove(id) == null) return;
        state.thread.retriedBackgroundInputs.remove(id);
        state.tx.put("background-input:" + id, null);
        if (turn.pendingInputs.remove(id)) turn.consumed.add(id);
    }

    private static TurnData scheduleBackgroundWakeup(State state) {
        var thread = state.thread;
        if (thread.status != Lifecycle.OPEN || thread.sessionClosed) return null;
        var active = current(state);
        if (active == null && thread.backgroundInputs.containsValue(true)) {
            var inputs =
                    thread.backgroundInputs.entrySet().stream()
                            .filter(Map.Entry::getValue)
                            .map(Map.Entry::getKey)
                            .toList();
            thread.backgroundInputs.replaceAll((id, wake) -> false);
            var receipt =
                    submit(
                            state,
                            thread.definition.key(),
                            "background:" + UUID.randomUUID(),
                            null,
                            true);
            active = requireTurn(state, receipt.turnId());
            active.wakeupInputs = inputs;
        }
        return active;
    }

    private static void attachBackgroundInputs(State state, TurnData turn) {
        for (String id : state.thread.backgroundInputs.keySet()) {
            if (turn.signals.containsKey(id)) continue;
            // A background result is available at the next reasoning boundary. It never resolves
            // an unrelated tool wait, approval or pause, or advances a retry deadline.
            turn.signals.put(
                    id,
                    new Signal(
                            id,
                            BackgroundCompletion.SIGNAL_KEY,
                            state.tx.get("background-input:" + id),
                            id));
            turn.pendingInputs.add(id);
        }
    }

    /** Follow unfinished delegation edges under the Session catalogue lock. */
    private static void rejectDelegationCycle(State catalogue, ThreadKey parent, ThreadKey child) {
        if (!catalogue.threads.containsKey(child.threadId())) return;
        var visited = new HashSet<ThreadKey>();
        var pending = new ArrayDeque<ThreadKey>();
        pending.add(child);
        while (!pending.isEmpty()) {
            var key = pending.removeFirst();
            if (key.equals(parent))
                throw error(
                        DurableException.Code.CONFLICT,
                        "Delegation would create a Thread dependency cycle");
            if (!visited.add(key)) continue;
            var state = relatedThread(catalogue, key);
            var turn = current(state);
            if (turn == null || !turn.hasTools) continue;
            for (var tool : turn.tools.values()) {
                if (tool.result.state().terminal()) continue;
                if (tool.jobWait != null && tool.jobWait.outcome() == null)
                    pending.add(jobChild(state, tool.jobWait.jobId()).thread());
                else if (tool.delegation != null
                        && tool.delegation.child != null
                        && !tool.delegation.target.detached()) {
                    var link = tool.delegation.child;
                    var childState = relatedThread(catalogue, link.thread());
                    if (!requireTurn(childState, link.turnId()).status.terminal())
                        pending.add(link.thread());
                }
            }
        }
    }

    @Override
    public DelegationView cancelDelegation(ExecutionRequest parent, String childTurnId) {
        return change(
                parent.session(),
                (catalogue, now) -> {
                    var state = relatedThread(catalogue, parent.thread());
                    var tool = delegationParent(state, parent);
                    var result =
                            cancelDelegation(
                                    catalogue,
                                    state,
                                    requireTurn(state, parent.turnId()),
                                    tool,
                                    childTurnId);
                    save(state);
                    return result;
                });
    }

    private static DelegationView cancelDelegation(
            State catalogue, State state, TurnData turn, ToolData tool, String childTurnId) {
        var parent = tool.request;
        var data = tool.delegation;
        if (childTurnId != null
                && (data == null || data.child == null || !childTurnId.equals(data.child.turnId())))
            throw error(DurableException.Code.CONFLICT, "Child Turn handle changed");
        if (data != null && data.child != null && data.target.detached()) return data.view(parent);
        if (data == null) {
            if (tool.result.state().terminal() && tool.result.state() != ExecutionState.CANCELLED)
                throw error(
                        DurableException.Code.CONFLICT,
                        "Execution has already settled without delegation");
            data = new DelegationData();
            tool.delegation = data;
        }
        if (!data.cancelRequested) {
            data.cancelRequested = true;
            if (data.child != null) {
                var childState = relatedThread(catalogue, data.child.thread());
                cancel(
                        childState,
                        data.child.turnId(),
                        "delegation-cancel:" + parent.executionId());
                save(childState);
                tool.cancellationStaged = true;
            }
            append(
                    state,
                    turn,
                    toolEvent(
                            "delegation-cancel:" + parent.executionId(),
                            "tool.delegation.cancel_requested",
                            DurableJson.value(
                                    Map.of(
                                            "executionId",
                                            parent.executionId(),
                                            "callId",
                                            parent.call().callId(),
                                            "child",
                                            DurableJson.value(data.child))),
                            parent.call().origin()));
        }
        return data.view(parent);
    }

    @Override
    public ToolExecution beginDispatch(Lease lease, String id, Executor.Capabilities capabilities) {
        return change(
                lease.thread(),
                (s, n) -> {
                    TurnData r = owned(s, lease, n);
                    ToolData t = requireTool(r, id);
                    checkCanDispatch(r, lease);
                    s.scheduleUnchanged = true;
                    return beginDispatch(s, r, t, capabilities);
                });
    }

    private static void checkCanDispatch(TurnData turn, Lease lease) {
        if (turn.cancel
                || turn.status == TurnStatus.PAUSING
                || turn.failedEpoch == lease.epoch()
                || turn.recovery != null && !turn.recovery.retryAllowed())
            throw error(DurableException.Code.CONFLICT, "Turn is stopping");
    }

    private static ToolExecution beginDispatch(
            State state, TurnData turn, ToolData tool, Executor.Capabilities capabilities) {
        var previous = tool.view();
        if (!tool.attempted && !tool.result.state().terminal()) {
            tool.attempted = true;
            tool.executorCapabilities = capabilities;
            append(
                    state,
                    turn,
                    toolEvent(
                            "dispatch:" + tool.request.executionId(),
                            "tool.dispatching",
                            DurableJson.value(
                                    Map.of(
                                            "executionId",
                                            tool.request.executionId(),
                                            "callId",
                                            tool.request.call().callId())),
                            tool.request.call().origin()));
        }
        return previous;
    }

    @Override
    public <T> T stageExecutionBatch(
            Lease lease,
            List<ExecutionRequest> requests,
            Executor.Capabilities capabilities,
            BiFunction<RecordStore.Transaction, List<ExecutionRequest>, T> stage) {
        return change(
                lease.thread(),
                (state, now) -> {
                    var turn = owned(state, lease, now);
                    checkCanDispatch(turn, lease);
                    var pending = new ArrayList<ExecutionRequest>();
                    for (var request : requests) {
                        var tool = requireTool(turn, request.executionId());
                        equal(
                                DurableJson.hash(tool.request),
                                DurableJson.hash(request),
                                "Execution request changed");
                        if (tool.result.state().terminal()) continue;
                        beginDispatch(state, turn, tool, capabilities);
                        tool.eventDriven = true;
                        turn.eventDrivenTools = true;
                        pending.add(request);
                    }
                    state.scheduleUnchanged =
                            true; // The active lease sets the Thread's recovery deadline.
                    return stage.apply(state.tx, List.copyOf(pending));
                });
    }

    @Override
    public <T> T stageExecutionCancellation(
            Lease lease, ExecutionRequest request, Function<RecordStore.Transaction, T> stage) {
        return change(
                lease.thread(),
                (state, now) -> {
                    var turn = owned(state, lease, now);
                    if (!turn.cancel && (turn.recovery == null || turn.recovery.retryAllowed()))
                        throw error(DurableException.Code.CONFLICT, "Turn is not stopping");
                    var tool = requireTool(turn, request.executionId());
                    equal(
                            DurableJson.hash(tool.request),
                            DurableJson.hash(request),
                            "Execution request changed");
                    if (!tool.eventDriven || !tool.attempted)
                        throw error(DurableException.Code.CONFLICT, "Execution is not queued");
                    state.scheduleUnchanged = true;
                    if (tool.result.state().terminal() || tool.cancellationStaged) return null;
                    var result = stage.apply(state.tx);
                    tool.cancellationStaged = true;
                    return result;
                });
    }

    @Override
    public void acceptResult(Lease lease, String id, ExecutionResult result) {
        acceptResult(lease.thread(), lease, id, result);
    }

    @Override
    public void acceptResult(ThreadKey key, String id, ExecutionResult result) {
        acceptResult(key, null, id, result);
    }

    private void acceptResult(ThreadKey key, Lease lease, String id, ExecutionResult result) {
        Objects.requireNonNull(result);
        if (result.state() == ExecutionState.NOT_FOUND)
            throw error(DurableException.Code.INVALID, "NOT_FOUND is not an accepted outcome");
        change(
                key,
                (s, n) -> {
                    String turnId = s.executions.get(id);
                    if (turnId == null)
                        throw error(DurableException.Code.NOT_FOUND, "Execution not found");
                    TurnData r = lease == null ? requireTurn(s, turnId) : owned(s, lease, n);
                    ToolData t = requireTool(r, id);
                    acceptResult(s, r, t, id, result);
                    return null;
                });
    }

    private void acceptResult(
            State s, TurnData r, ToolData t, String id, ExecutionResult observation) {
        var result = observation.recoveryState();
        if (!t.attempted && result.state() != ExecutionState.CANCELLED)
            throw error(DurableException.Code.CONFLICT, "Execution has not been dispatched");
        if (t.result.state().terminal()) {
            if (result.state().terminal())
                equal(
                        DurableJson.hash(t.result),
                        DurableJson.hash(result),
                        "Frozen result changed");
            return;
        }
        if (DurableJson.hash(t.result).equals(DurableJson.hash(result))) return;
        t.result = result;
        if (result.state().terminal()) r.pendingToolResults--;
        s.dispatchReason = TurnDispatch.Reason.TOOL_RESULT;
        r.nextAttemptAt = 0; // Accepted result and durable recovery work are the same
        // transaction.
        append(
                s,
                r,
                toolEvent(
                        "outcome:" + id + ":" + (++t.resultRevision),
                        result.state().terminal() ? "tool.result.accepted" : "tool.progress",
                        DurableJson.value(
                                Map.of(
                                        "executionId",
                                        id,
                                        "callId",
                                        t.request.call().callId(),
                                        "result",
                                        result)),
                        t.request.call().origin()));
    }

    private static EventInput toolEvent(
            String id, String type, JsonNode data, RunStepRef position) {
        return new EventInput(
                id,
                type,
                data,
                position == null ? null : position.runId(),
                position == null ? null : position.stepId());
    }

    @Override
    public void acceptExecutionEvent(ExecutionMessages.Event event) {
        acceptExecutionEvents(event.request().thread(), ignored -> List.of(event));
    }

    @Override
    public ExecutionUpdate acceptExecutionEvents(
            ThreadKey thread,
            Function<RecordStore.Transaction, List<ExecutionMessages.Event>> receive) {
        var update =
                changeAndRead(
                        thread,
                        "acceptExecutionEvents",
                        thread.storageKey(),
                        (state, now) -> {
                            var accepted = new ArrayList<ExecutionMessages.Event>();
                            for (var event : receive.apply(state.tx)) {
                                ExecutionMessages.validate(event);
                                if (!thread.equals(event.request().thread()))
                                    throw error(
                                            DurableException.Code.INVALID,
                                            "Execution event targets another Thread");
                                if (applyExecutionEvent(state, event)) accepted.add(event);
                            }
                            state.scheduleUnchanged = accepted.isEmpty();
                            return List.copyOf(accepted);
                        },
                        (state, accepted) ->
                                new ExecutionUpdate(
                                        accepted,
                                        state.scheduleUnchanged
                                                ? null
                                                : dispatchSchedule(state, state.tx.now())));
        if (ExecutionResultCommitEvent.TYPE.isEnabled()) {
            for (var accepted : update.accepted()) {
                if (accepted.result() == null || !accepted.result().state().terminal()) continue;
                var timing = new ExecutionResultCommitEvent();
                timing.executionId = accepted.request().executionId();
                timing.turnId = accepted.request().turnId();
                timing.sequence = accepted.sequence();
                timing.commit();
            }
        }
        return update;
    }

    private boolean applyExecutionEvent(State s, ExecutionMessages.Event event) {
        var request = event.request();
        var r = requireTurn(s, request.turnId());
        var t = requireTool(r, request.executionId());
        equal(
                DurableJson.hash(t.request),
                event.requestDigest(),
                "Execution source request differs");
        String part =
                "source:"
                        + DurableJson.hash(request.executionId())
                        + ":"
                        + positionKey(event.sequence());
        String digest = DurableJson.hash(event);
        if (event.sequence() <= t.sourceSequence) {
            var old = s.tx.get(part);
            equal(old == null ? null : old.asText(), digest, "Source event content changed");
            return false;
        }
        if (event.sequence() != t.sourceSequence + 1)
            throw error(DurableException.Code.CONFLICT, "Source event prefix is incomplete");
        if (!t.attempted || t.result.state().terminal())
            throw error(DurableException.Code.CONFLICT, "Source event outside active execution");
        acceptResult(s, r, t, request.executionId(), event.result());
        t.sourceSequence = event.sequence();
        s.tx.put(part, DurableJson.value(digest));
        return true;
    }

    @Override
    public DurableUsage usage(
            SessionKey session,
            String threadId,
            String turnId,
            String runId,
            boolean includeTools) {
        if (threadId == null && turnId != null || turnId == null && runId != null)
            throw error(DurableException.Code.INVALID, "Usage scope is missing its parent");
        if (threadId != null)
            return inspect(
                    new ThreadKey(session, threadId),
                    (s, now) -> {
                        var usage = new DurableUsage.Accumulator();
                        collectUsage(s, turnId, runId, includeTools, usage);
                        return usage.snapshot();
                    });
        return inspect(
                session,
                (s, now) -> {
                    var usage = new DurableUsage.Accumulator();
                    for (var registered : s.threads.values())
                        collectUsage(
                                relatedThread(s, registered.definition.key()),
                                null,
                                null,
                                includeTools,
                                usage);
                    return usage.snapshot();
                });
    }

    private static Iterable<JsonNode> toolProjections(State s, String turnId) {
        // Older turns can have projections predating the index, even if they are still active.
        if (turnId == null || !requireTurn(s, turnId).toolProjectionsIndexed)
            return s.projectedTools.values();
        String prefix = turnDetailPrefix(turnId) + "tool-index:";
        var result = new ArrayList<JsonNode>();
        String after = null;
        while (true) {
            var page = s.tx.parts(prefix, after, 256);
            if (page.isEmpty()) return result;
            s.tx.prefetch(
                    page.stream()
                            .map(
                                    part ->
                                            TransactionMap.partKey(
                                                    "tool-view:", part.value().asText()))
                            .toList());
            for (var part : page) result.add(s.projectedTools.get(part.value().asText()));
            if (page.size() < 256) return result;
            after = page.get(page.size() - 1).key();
        }
    }

    private static void collectUsage(
            State s,
            String turnId,
            String runId,
            boolean includeTools,
            DurableUsage.Accumulator usage) {
        Consumer<String> turn =
                id -> {
                    var data = requireTurn(s, id);
                    if (data.features != null && !data.features.modelAccounting())
                        usage.unmetered();
                    var records = invocations(s, data);
                    Consumer<String> run =
                            runKey -> {
                                boolean terminal = records.run(runKey).status().terminal();
                                scanIds(
                                        s.threadTx,
                                        records.modelOrder(runKey, null),
                                        call -> records.addUsage(usage, runKey, call, terminal));
                            };
                    if (runId == null) scanIds(s.threadTx, records.runOrder(), run);
                    else run.accept(runId);
                };
        if (turnId == null) scanIds(s.threadTx, "queue:", turn);
        else turn.accept(turnId);
        if (!includeTools) return;
        for (var projection : toolProjections(s, turnId)) {
            if (turnId != null && !turnId.equals(projection.path("turnId").asText())) continue;
            var data = projection.required("data");
            if (runId == null || runId.equals(data.path("origin").path("runId").asText()))
                usage.tool(data);
        }
    }

    @Override
    public TurnTaskGraph taskGraph(ThreadKey key, String turnId) {
        return inspect(
                key,
                (s, now) -> {
                    var turn = requireTurn(s, turnId);
                    var records = invocations(s, turn);
                    var runs = new ArrayList<RunView>();
                    var steps = new ArrayList<StepView>();
                    var models = new ArrayList<TurnTaskGraph.Model>();
                    scanIds(
                            s.threadTx,
                            records.runOrder(),
                            runId -> {
                                runs.add(records.run(runId));
                                scanIds(
                                        s.threadTx,
                                        records.stepOrder(runId),
                                        stepId -> steps.add(records.step(runId, stepId)));
                                scanIds(
                                        s.threadTx,
                                        records.modelOrder(runId, null),
                                        callId -> {
                                            var model = records.modelCall(runId, callId);
                                            models.add(
                                                    new TurnTaskGraph.Model(
                                                            callId,
                                                            new RunStepRef(runId, model.stepId()),
                                                            model.status()));
                                        });
                            });
                    var tools = new ArrayList<TurnTaskGraph.Tool>();
                    for (var projection : toolProjections(s, turnId)) {
                        if (!turnId.equals(projection.path("turnId").asText())) continue;
                        var data = projection.required("data");
                        tools.add(
                                new TurnTaskGraph.Tool(
                                        data.required("callId").asText(),
                                        data.path("name").asText(null),
                                        data.path("executionId").asText(null),
                                        ToolExecutionStatus.valueOf(
                                                data.required("status").asText()),
                                        data.path("phase").asText(null),
                                        turn.status.terminal()
                                                ? null
                                                : DurableJson.convert(
                                                        data.get("phaseWait"), WaitCondition.class),
                                        DurableJson.convert(data.get("origin"), RunStepRef.class),
                                        data.path("applied").asBoolean(),
                                        DurableJson.convert(
                                                data.get("appliedAt"), RunStepRef.class),
                                        DurableJson.convert(
                                                data.get("child"), DelegationLink.class),
                                        data.path("call").path("parentCallId").asText(null)));
                    }
                    tools.sort(Comparator.comparing(TurnTaskGraph.Tool::callId));
                    return new TurnTaskGraph(
                            view(s, turn), blockers(s, turn, now), runs, steps, models, tools);
                });
    }

    private static void scanIds(
            RecordStore.Transaction tx, String prefix, Consumer<String> consumer) {
        String after = null;
        while (true) {
            var page = tx.parts(prefix, after, 256);
            for (var part : page) consumer.accept(part.value().asText());
            if (page.size() < 256) return;
            after = page.get(page.size() - 1).key();
        }
    }

    @Override
    public ToolExecutionView toolExecution(
            ThreadKey key, String turnId, String callId, String requestedId) {
        if ((callId == null) == (requestedId == null))
            throw error(DurableException.Code.INVALID, "Select exactly one tool ID");
        String id =
                requestedId == null
                        ? executionId(key, turnId, DurableJson.providerCallId(callId))
                        : DurableJson.text(requestedId, "executionId");
        return inspect(
                key,
                (s, now) -> {
                    var turn = requireTurn(s, turnId);
                    var tool = requestedId != null ? requireTool(turn, id) : turn.tools.get(id);
                    var resolvedCall = tool == null ? callId : tool.request.call().callId();
                    var projection =
                            s.projectedTools.get(
                                    EventProjection.toolId(key.threadId(), turnId, resolvedCall));
                    if (projection == null)
                        throw error(DurableException.Code.NOT_FOUND, "Tool not found");
                    var data = projection.path("data");
                    long updatedAt = projection.path("updatedAt").asLong();
                    if (tool == null) {
                        var status = ToolExecutionStatus.valueOf(data.path("status").asText());
                        return new ToolExecutionView(
                                resolvedCall,
                                null,
                                data.path("name").asText(null),
                                status,
                                data.path("applied").asBoolean(),
                                DurableJson.convert(data.get("origin"), RunStepRef.class),
                                DurableJson.convert(data.get("appliedAt"), RunStepRef.class),
                                status == ToolExecutionStatus.WAITING
                                                || status == ToolExecutionStatus.UNKNOWN
                                        ? data.path("reason").asText(null)
                                        : null,
                                updatedAt,
                                null);
                    }
                    var status =
                            tool.result.state() == ExecutionState.PENDING
                                    ? (tool.attempted
                                            ? ToolExecutionStatus.DISPATCHED
                                            : ToolExecutionStatus.REQUESTED)
                                    : ToolExecutionStatus.valueOf(tool.result.state().name());
                    return new ToolExecutionView(
                            resolvedCall,
                            id,
                            tool.request.call().name(),
                            status,
                            tool.applied,
                            tool.request.call().origin(),
                            tool.appliedAt,
                            tool.result.error(),
                            updatedAt,
                            tool.executorCapabilities);
                });
    }

    private record ResourceReceipt(String digest, JsonNode result) {}

    private static JsonNode resourceReceipt(
            State state, Lease lease, long now, String receiptKey, String digest) {
        owned(state, lease, now);
        var prior = state.threadTx.get(receiptKey);
        if (prior == null) return null;
        var receipt = DurableJson.convert(prior, ResourceReceipt.class);
        equal(receipt.digest(), digest, "Resource operation identity changed");
        return receipt.result();
    }

    private record UploadCheck(JsonNode receipt, boolean conflict) {}

    private JsonNode beforeResourceUpload(
            Lease lease, SessionResources.Request request, String receiptKey, String digest) {
        var check =
                inspect(
                        lease.thread(),
                        (s, now) -> {
                            var prior = resourceReceipt(s, lease, now, receiptKey, digest);
                            return new UploadCheck(
                                    prior, prior == null && !resourceConditionMatches(s, request));
                        });
        if (!check.conflict()) return check.receipt();
        // The key or the receipt may have changed since the read-only preflight.
        // Persist a zero receipt only while the condition still fails under the write lock.
        return store.transaction(
                lease.thread().storageKey(),
                tx -> {
                    var s = threadState(tx, lease.thread());
                    var prior = resourceReceipt(s, lease, tx.now(), receiptKey, digest);
                    if (prior != null || resourceConditionMatches(s, request)) return prior;
                    return recordResourceReceipt(s, receiptKey, digest, 0);
                });
    }

    private static boolean resourceConditionMatches(State state, SessionResources.Request request) {
        if (request.operation() != SessionResources.Operation.CAS) return true;
        var value = state.threadTx.get(resourceKey(request.namespace(), request.key()));
        return request.expectedVersion()
                == (value == null ? 0 : value.required("version").asLong());
    }

    private static JsonNode recordResourceReceipt(
            State state, String receiptKey, String digest, long position) {
        var result = DurableJson.value(new SessionResources.Mutation(position));
        state.threadTx.put(receiptKey, DurableJson.value(new ResourceReceipt(digest, result)));
        return result;
    }

    private static String resourceKey(List<String> namespace, String key) {
        return resourcePrefix(namespace) + DurableJson.hash(key);
    }

    private SessionResources.Value hydrateResource(
            SessionKey session, SessionResources.Value value) {
        return new SessionResources.Value(
                value.namespace(),
                value.key(),
                readContent(session, value.value()),
                value.version());
    }

    @Override
    public JsonNode resource(Lease lease, SessionResources.Request request) {
        if (request.operation().readOnly()) {
            var stored =
                    inspect(
                            lease.thread(),
                            (s, now) -> {
                                owned(s, lease, now);
                                if (request.operation() == SessionResources.Operation.GET)
                                    return DurableJson.copy(
                                            s.threadTx.get(
                                                    resourceKey(
                                                            request.namespace(), request.key())));
                                if (request.limit() == 0) return DurableJson.value(List.of());
                                String prefix = resourcePrefix(request.namespace());
                                String after = null;
                                if (request.offset() > 0) {
                                    var skipped = s.threadTx.keys(prefix, null, request.offset());
                                    if (skipped.size() < request.offset())
                                        return DurableJson.value(List.of());
                                    after = skipped.get(skipped.size() - 1);
                                }
                                return DurableJson.value(
                                        s.threadTx.parts(prefix, after, request.limit()).stream()
                                                .map(RecordStore.Part::value)
                                                .toList());
                            });
            if (stored.isNull()) return stored;
            if (request.operation() == SessionResources.Operation.GET)
                return DurableJson.value(
                        hydrateResource(
                                lease.session(),
                                DurableJson.convert(stored, SessionResources.Value.class)));
            var values = new ArrayList<SessionResources.Value>();
            for (var value : stored)
                values.add(
                        hydrateResource(
                                lease.session(),
                                DurableJson.convert(value, SessionResources.Value.class)));
            return DurableJson.value(values);
        }
        String digest = DurableJson.hash(request);
        String receiptKey =
                "resource-receipt:"
                        + DurableJson.hash(List.of(lease.turnId(), request.requestId()));
        JsonNode content;
        if (request.operation() == SessionResources.Operation.DELETE) {
            content = DurableJson.value(null);
        } else {
            var externalBytes = externalContentBytes(request.value(), false);
            if (externalBytes != null) {
                var prior = beforeResourceUpload(lease, request, receiptKey, digest);
                if (prior != null) return prior;
            }
            content = storeContent(lease.session(), request.value(), externalBytes);
        }
        return change(
                lease.thread(),
                (s, now) -> {
                    // Ownership and the receipt may have changed during the upload.
                    var prior = resourceReceipt(s, lease, now, receiptKey, digest);
                    s.scheduleUnchanged = true;
                    if (prior != null) return prior;
                    long position = 0;
                    if (resourceConditionMatches(s, request)) {
                        String key = resourceKey(request.namespace(), request.key());
                        position = ++s.thread.resourcePosition;
                        var change =
                                new ResourceChange(
                                        request.namespace(), request.key(), content, position);
                        s.threadTx.put(key, content.isNull() ? null : DurableJson.value(change));
                        s.threadTx.put(
                                "resource-history:"
                                        + s.thread.journalBranch
                                        + ":"
                                        + positionKey(position),
                                DurableJson.value(change));
                    }
                    return recordResourceReceipt(s, receiptKey, digest, position);
                });
    }

    private record ResourceChange(
            List<String> namespace, String key, JsonNode value, long version) {}

    private static String resourcePrefix(List<String> namespace) {
        return "resource:" + DurableJson.hash(namespace) + ":";
    }

    private static SessionResources.Version resourceVersion(State state) {
        return new SessionResources.Version(
                state.thread.journalBranch, state.thread.resourcePosition);
    }

    @Override
    public SessionResources.Snapshot resourceSnapshot(
            Lease lease, SessionResources.Version requested) {
        var stored =
                inspect(
                        lease.thread(),
                        (s, now) -> {
                            owned(s, lease, now);
                            var current = resourceVersion(s);
                            if (requested != null && !requested.branch().equals(current.branch()))
                                throw error(
                                        DurableException.Code.CONFLICT,
                                        "Resource snapshot belongs to another branch");
                            if (requested != null && requested.position() > current.position())
                                throw error(
                                        DurableException.Code.CONFLICT,
                                        "Resource snapshot is ahead of the Thread");
                            if (requested != null && !requested.equals(current))
                                return new SessionResources.Snapshot(
                                        requested, historicalResources(s, requested));
                            var values = new ArrayList<SessionResources.Value>();
                            String after = null;
                            while (true) {
                                var page = s.threadTx.parts("resource:", after, 256);
                                for (var part : page)
                                    values.add(
                                            DurableJson.convert(
                                                    part.value(), SessionResources.Value.class));
                                if (page.size() < 256)
                                    return new SessionResources.Snapshot(current, values);
                                after = page.get(page.size() - 1).key();
                            }
                        });
        return new SessionResources.Snapshot(
                stored.version(),
                stored.values().stream()
                        .map(value -> hydrateResource(lease.session(), value))
                        .toList());
    }

    private static List<SessionResources.Value> historicalResources(
            State state, SessionResources.Version version) {
        var values = new LinkedHashMap<String, SessionResources.Value>();
        String prefix = "resource-history:" + version.branch() + ":";
        String after = null;
        long position = 0;
        while (position < version.position()) {
            var page =
                    state.threadTx.parts(
                            prefix, after, (int) Math.min(256, version.position() - position));
            if (page.isEmpty())
                throw error(DurableException.Code.INCOMPATIBLE, "Resource history is incomplete");
            for (var part : page) {
                if (!part.key().equals(prefix + positionKey(++position)))
                    throw error(
                            DurableException.Code.INCOMPATIBLE,
                            "Resource history is discontinuous");
                var entry = DurableJson.convert(part.value(), ResourceChange.class);
                var key = resourceKey(entry.namespace(), entry.key());
                if (entry.value() == null || entry.value().isNull()) values.remove(key);
                else
                    values.put(
                            key,
                            new SessionResources.Value(
                                    entry.namespace(),
                                    entry.key(),
                                    entry.value(),
                                    entry.version()));
                after = part.key();
            }
        }
        return List.copyOf(values.values());
    }

    @Override
    public List<SessionResources.Value> checkpointResources(ThreadKey session, long position) {
        var values =
                inspect(
                        session,
                        (s, now) -> {
                            var checkpoint = checkpointRecord(s, position);
                            return historicalResources(
                                    s,
                                    new SessionResources.Version(
                                            checkpoint.branch(), checkpoint.resourcePosition()));
                        });
        return values.stream().map(value -> hydrateResource(session.session(), value)).toList();
    }

    @Override
    public void signal(ThreadKey key, String turnId, Signal signal) {
        change(
                key,
                (s, n) -> {
                    acceptSignal(s, requireTurn(s, turnId), signal);
                    return null;
                });
    }

    private static void requireSupplementalInputs(TurnData turn) {
        // Legacy turns and direct low-level claims predate execution feature declarations.
        if (turn.features != null && !turn.features.supplementalInputs())
            throw error(
                    DurableException.Code.INVALID,
                    "Harness does not accept supplemental inputs. Submit a new Turn instead");
    }

    private static void acceptInput(
            State state, TurnData turn, String requestId, String kind, JsonNode input) {
        acceptSignal(
                state,
                turn,
                new Signal(
                        requestId,
                        "input:" + kind,
                        input,
                        inputMessageId(turn.id, requestId, kind)));
        inputMessage(state, turn, requestId, kind, input);
    }

    private static String signalEventId(String kind, String turnId, String signalId) {
        String literal = kind + ":" + turnId + ":" + signalId;
        return literal.length() <= DurableJson.MAX_TEXT_LENGTH
                ? literal
                : kind + "-ref:" + DurableJson.hash(List.of(turnId, signalId));
    }

    private static void acceptSignal(State s, TurnData r, Signal signal) {
        Signal old = r.signals.get(signal.id());
        if (old != null) {
            equal(DurableJson.hash(old), DurableJson.hash(signal), "Signal content changed");
            return;
        }
        if (r.withdrawn.contains(signal.id()))
            throw error(DurableException.Code.CONFLICT, "Input was withdrawn");
        if (r.status.terminal()) throw error(DurableException.Code.CONFLICT, "Turn is terminal");
        if (WaitCondition.NATIVE_TOOL_RECONCILIATION.equals(signal.key())
                && (!awaitingNativeToolReconciliation(r)
                        || waitSatisfied(r, r.waiting, s.tx.now())))
            throw error(
                    DurableException.Code.CONFLICT,
                    "Turn is not accepting native tool reconciliation");
        r.signals.put(signal.id(), signal);
        if (("input:steer".equals(signal.key()) || "input:inject".equals(signal.key()))
                && !r.withdrawn.contains(signal.id())) r.pendingInputs.add(signal.id());
        r.nextAttemptAt = 0;
        append(
                s,
                r,
                new EventInput(
                        signalEventId("signal", r.id, signal.id()),
                        "signal.accepted",
                        DurableJson.value(
                                Map.of(
                                        "id",
                                        DurableJson.hash(List.of(r.id, signal.id())),
                                        "turnId",
                                        r.id,
                                        "signalId",
                                        signal.id(),
                                        "key",
                                        signal.key(),
                                        "status",
                                        "accepted"))));
    }

    @Override
    public void withdraw(ThreadKey key, String turnId, String signalId, String requestId) {
        DurableJson.text(signalId, "signalId");
        DurableJson.text(requestId, "requestId");
        change(
                key,
                (s, n) -> {
                    var signal = requireTurn(s, turnId).signals.get(signalId);
                    if (signal != null
                            && WaitCondition.NATIVE_TOOL_RECONCILIATION.equals(signal.key()))
                        throw error(
                                DurableException.Code.INVALID,
                                "Native reconciliation requires a lease to reject");
                    withdraw(s, turnId, signalId, requestId);
                    return null;
                });
    }

    @Override
    public void rejectNativeToolReconciliation(Lease lease, String signalId) {
        DurableJson.text(signalId, "signalId");
        change(
                lease.thread(),
                (s, n) -> {
                    var turn = owned(s, lease, n);
                    var signal = turn.signals.get(signalId);
                    if (signal == null
                            || !WaitCondition.NATIVE_TOOL_RECONCILIATION.equals(signal.key()))
                        throw error(
                                DurableException.Code.INVALID,
                                "Native reconciliation signal required");
                    withdraw(
                            s,
                            turn.id,
                            signalId,
                            "native-reconciliation-rejected:"
                                    + DurableJson.hash(List.of(turn.id, signalId)));
                    return null;
                });
    }

    private static void withdraw(State s, String turnId, String signalId, String requestId) {
        String identity = "withdraw:" + requestId;
        String digest = DurableJson.hash(List.of(turnId, signalId));
        String prior = s.commands.get(identity);
        if (prior != null) {
            equal(prior, digest, "Withdrawal identity changed");
            return;
        }
        TurnData turn = requireTurn(s, turnId);
        if (turn.consumed.contains(signalId))
            throw error(DurableException.Code.CONFLICT, "Input already applied");
        if (turn.status.terminal()) throw error(DurableException.Code.CONFLICT, "Turn is terminal");
        if (!turn.withdrawn.contains(signalId)) turn.withdrawn.add(signalId);
        turn.pendingInputs.remove(signalId);
        s.commands.put(identity, digest);
        append(
                s,
                turn,
                new EventInput(
                        signalEventId("withdraw", turnId, signalId),
                        "signal.withdrawn",
                        DurableJson.value(
                                Map.of(
                                        "id",
                                        DurableJson.hash(List.of(turnId, signalId)),
                                        "turnId",
                                        turnId,
                                        "signalId",
                                        signalId,
                                        "status",
                                        "withdrawn"))));
    }

    @Override
    public void cancel(ThreadKey key, String turnId, String requestId) {
        DurableJson.text(requestId, "requestId");
        change(
                key,
                (s, n) -> {
                    cancel(s, turnId, requestId);
                    return null;
                });
    }

    private static void pause(State s, TurnData turn, String requestId, long now) {
        if (turn.status == TurnStatus.PAUSING || turn.status == TurnStatus.PAUSED) return;
        turn.status = TurnStatus.PAUSING;
        turn.pauseRevision = ++turn.revision;
        append(
                s,
                turn,
                new EventInput(
                        "pause:" + turn.id + ":" + turn.revision,
                        "turn.pause_requested",
                        DurableJson.value(
                                Map.of("requestId", requestId, "revision", turn.revision))));
        if (turn.owner == null || turn.expiresAt <= now)
            completePause(s, turn, now, turn.owner != null);
    }

    private static void completePause(State s, TurnData turn, long now, boolean lost) {
        invocations(s, turn).abandon(now, lost);
        turn.owner = null;
        turn.expiresAt = 0;
        turn.status = TurnStatus.PAUSED;
        turn.revision++;
        append(
                s,
                turn,
                new EventInput(
                        "paused:" + turn.id + ":" + turn.revision, "turn.paused", lifecycle(turn)));
    }

    private static void resume(State s, TurnData turn, ControlCommand command, long now) {
        if (turn.status != TurnStatus.PAUSED || turn.revision != command.expectedRevision())
            throw error(DurableException.Code.CONFLICT, "Observed pause has changed");
        // An invocation can stop after recording an interaction but before choosing its wait.
        if (turn.waiting == null) {
            for (String id : turn.pendingInteractions) {
                var interaction = s.interactions.get(id);
                if (!interaction.path("automatic").asBoolean()) {
                    var condition =
                            new WaitCondition(Interaction.effectiveSignalKey(interaction), 0);
                    if (!waitSatisfied(turn, condition, now)) {
                        turn.waiting = condition;
                        break;
                    }
                }
            }
        }
        boolean waiting =
                turn.tools.values().stream().anyMatch(t -> !t.result.state().terminal())
                        || turn.waiting != null && !waitSatisfied(turn, turn.waiting, now);
        turn.status =
                waiting
                        ? TurnStatus.WAITING
                        : turn.epoch == 0 ? TurnStatus.QUEUED : TurnStatus.RUNNING;
        turn.revision++;
        append(
                s,
                turn,
                new EventInput(
                        "resumed:" + turn.id + ":" + turn.revision,
                        "turn.resumed",
                        lifecycle(turn)));
    }

    private static boolean waitSatisfied(TurnData turn, WaitCondition wait, long now) {
        return wait.deadline() > 0 && wait.deadline() <= now
                || turn.signals.values().stream()
                        .anyMatch(
                                signal ->
                                        wait.matches(signal.key())
                                                && !turn.consumed.contains(signal.id())
                                                && !turn.withdrawn.contains(signal.id()));
    }

    /** A cancelling Turn can park for, and then commit, verified native tool evidence. */
    private static boolean nativeCancellationRepair(TurnData turn, Commit command) {
        if (command.changes() != null
                || !command.tools().isEmpty()
                || !command.output().isNull()
                || command.error() != null
                || command.run() != null
                || !command.steps().isEmpty()
                || !command.appliedResults().isEmpty()
                || command.events().stream()
                        .anyMatch(event -> !"tool.call.updated".equals(event.type()))) return false;
        if (command.journal() == null) {
            return command.status() == TurnStatus.WAITING
                    && command.waiting() != null
                    && WaitCondition.NATIVE_TOOL_RECONCILIATION.equals(command.waiting().key());
        }
        if (command.status() != TurnStatus.RUNNING) return false;
        var entries = command.journal().entries();
        if (command.consumedSignals().isEmpty()) {
            return entries.size() == 1
                    && "durable/tool_normalized".equals(entries.get(0).path("type").asText());
        }
        return awaitingNativeToolReconciliation(turn)
                && command.consumedSignals().stream()
                        .allMatch(
                                id -> {
                                    Signal signal = turn.signals.get(id);
                                    return signal != null
                                            && WaitCondition.NATIVE_TOOL_RECONCILIATION.equals(
                                                    signal.key())
                                            && !turn.consumed.contains(id)
                                            && !turn.withdrawn.contains(id);
                                })
                && entries.stream()
                        .anyMatch(entry -> "recovery/applied".equals(entry.path("type").asText()))
                && entries.stream()
                        .allMatch(
                                entry ->
                                        Set.of(
                                                        "tool/result",
                                                        "recovery/applied",
                                                        "state/checkpoint")
                                                .contains(entry.path("type").asText()));
    }

    private static boolean awaitingNativeToolReconciliation(TurnData turn) {
        return turn.waiting != null
                && WaitCondition.NATIVE_TOOL_RECONCILIATION.equals(turn.waiting.key());
    }

    private static void cancel(State s, String turnId, String requestId) {
        String command = "cancel:" + requestId;
        String old = s.commands.get(command);
        if (old != null) {
            equal(old, turnId, "Cancel request belongs to another turn");
            return;
        }
        TurnData turn = requireTurn(s, turnId);
        s.commands.put(command, turnId);
        requestCancellation(s, turn, requestId);
    }

    private static void requestCancellation(State state, TurnData turn, String requestId) {
        if (turn.status.terminal() || turn.cancel) return;
        turn.cancel = true;
        boolean queued = turn.epoch == 0;
        turn.status = queued ? TurnStatus.CANCELLED : TurnStatus.CANCELLING;
        turn.nextAttemptAt = 0;
        append(
                state,
                turn,
                new EventInput(
                        "cancel:" + turn.id,
                        "turn.cancel_requested",
                        DurableJson.value(Map.of("requestId", requestId))));
        if (queued) {
            closePendingInteractions(state, turn);
            append(
                    state,
                    turn,
                    new EventInput("cancelled:" + turn.id, "turn.cancelled", lifecycle(turn)));
            stageThreadResult(state, turn);
        }
    }

    private static void closePendingInteractions(State state, TurnData turn) {
        for (String id : List.copyOf(turn.pendingInteractions)) {
            var interaction = (ObjectNode) state.interactions.get(id).deepCopy();
            interaction.put("status", "cancelled");
            append(
                    state,
                    turn,
                    new EventInput(
                            "terminal-interaction:" + DurableJson.hash(List.of(turn.id, id)),
                            "interaction.resolved",
                            interaction));
        }
    }

    private static String confirmationAppliedId(String turnId, String signalId) {
        return "confirmation-applied:" + DurableJson.hash(List.of(turnId, signalId));
    }

    private static void appendApprovalApplied(State state, TurnData turn, Signal signal) {
        if (!Interaction.isSignalKey(signal.key()) || !signal.value().isBoolean()) return;
        var response = state.messages.get(inputMessageId(turn.id, signal.id(), "respond"));
        if (response == null || !response.hasNonNull("interactionId")) return;
        String interactionId = response.required("interactionId").asText();
        var interaction = state.interactions.get(interactionId);
        if (interaction == null || !"confirmation".equals(interaction.path("kind").asText()))
            return;
        append(
                state,
                turn,
                new EventInput(
                        confirmationAppliedId(turn.id, signal.id()),
                        "confirmation.applied",
                        DurableJson.value(
                                Map.of(
                                        "interactionId",
                                        interactionId,
                                        "requestId",
                                        signal.id(),
                                        "allowed",
                                        signal.value().asBoolean()))));
    }

    @Override
    public ActiveTurnCancellation cancelActiveTurns(
            SessionKey session, String requestId, String threadId) {
        DurableJson.text(requestId, "requestId");
        String command = "control:" + requestId;
        String digest = DurableJson.hash(List.of("cancelActiveTurns", DurableJson.value(threadId)));
        String operationId = DurableJson.hash(requestId);
        String receiptKey = "control-receipt:" + operationId;
        return change(
                session,
                (state, now) -> {
                    if (state.admissions.containsKey(requestId))
                        throw error(
                                DurableException.Code.CONFLICT,
                                "Request identity belongs to a submission");
                    String previous = state.commands.get(command);
                    if (previous != null) {
                        equal(previous, digest, "Command identity/content changed");
                        return DurableJson.convert(
                                state.tx.get(receiptKey), ActiveTurnCancellation.class);
                    }
                    requireOpen(state.session.status(), "Session");
                    var keys =
                            threadId == null
                                    ? state.threads.values().stream()
                                            .filter(thread -> thread.status == Lifecycle.OPEN)
                                            .map(thread -> thread.definition.key())
                                            .sorted(Comparator.comparing(ThreadKey::threadId))
                                            .toList()
                                    : List.of(new ThreadKey(session, threadId));
                    var targets = new ArrayList<CancelTarget>();
                    for (var key : keys) {
                        var execution = relatedThread(state, key);
                        if (execution.thread.status != Lifecycle.OPEN && threadId == null) continue;
                        requireOpen(execution.thread.status, "Thread");
                        var turn = current(execution);
                        if (turn == null || turn.epoch == 0) continue;
                        execution.dispatchReason = TurnDispatch.Reason.CONTROL;
                        requestCancellation(execution, turn, requestId);
                        turn.activeCancellationRequests.add(operationId);
                        save(execution);
                        targets.add(new CancelTarget(key.threadId(), turn.id));
                    }
                    var receipt = new ActiveTurnCancellation(requestId, threadId, targets, now);
                    var data = DurableJson.value(receipt);
                    append(
                            state,
                            null,
                            new EventInput(
                                    "active-cancel:" + operationId, "turns.cancel_requested", data),
                            threadId);
                    if (targets.isEmpty())
                        appendActiveCancellationApplied(state, operationId, data);
                    else
                        state.tx.put(
                                "active-cancel-remaining:" + operationId,
                                DurableJson.value(targets.size()));
                    state.commands.put(command, digest);
                    state.tx.put(receiptKey, data);
                    return receipt;
                });
    }

    private static void settleActiveCancellations(State state, TurnData turn) {
        if (turn.activeCancellationRequests.isEmpty()) return;
        if (state.catalogue == null) throw new SessionCoordinationRequired();
        state = state.catalogue;
        for (String operationId : turn.activeCancellationRequests) {
            String key = "active-cancel-remaining:" + operationId;
            int remaining = state.tx.get(key).asInt();
            if (remaining == 1) {
                appendActiveCancellationApplied(
                        state, operationId, state.tx.get("control-receipt:" + operationId));
                state.tx.put(key, null);
            } else state.tx.put(key, DurableJson.value(remaining - 1));
        }
        turn.activeCancellationRequests.clear();
    }

    private static void appendActiveCancellationApplied(
            State state, String operationId, JsonNode receipt) {
        append(
                state,
                null,
                new EventInput(
                        "active-cancel-applied:" + operationId, "turns.cancel_applied", receipt),
                receipt.path("threadId").asText(null));
    }

    @Override
    public Snapshot snapshot(ThreadKey key) {
        return inspect(
                key,
                (state, now) ->
                        new Snapshot(
                                key.session(),
                                snapshotTurns(state),
                                projection(state),
                                Long.toString(state.sequence),
                                cursor(state, state.sequence)));
    }

    private static List<TurnView> snapshotTurns(State state) {
        return LongStream.rangeClosed(1, state.admitted)
                .mapToObj(
                        i ->
                                view(
                                        state,
                                        requireTurn(
                                                state,
                                                state.tx
                                                        .get("turn-order:" + positionKey(i))
                                                        .asText())))
                .toList();
    }

    @Override
    public EventPage events(ThreadKey key, String after, int limit) {
        limit(limit);
        return inspect(
                key,
                (state, now) -> {
                    long pos = position(state, after);
                    checkEventRetention(state, pos);
                    long end = Math.min(state.sequence, pos + limit);
                    var page = new ArrayList<PublicEvent>();
                    if (pos < end) {
                        var parts =
                                state.tx.parts(
                                        "event:", "event:" + positionKey(pos), (int) (end - pos));
                        for (var part : parts)
                            page.add(DurableJson.convert(part.value(), PublicEvent.class));
                    }
                    return new EventPage(
                            page,
                            cursor(state, end),
                            cursor(state, state.sequence),
                            Long.toString(end),
                            Long.toString(state.sequence));
                });
    }

    @Override
    public EventPage eventsBefore(ThreadKey key, String before, int limit) {
        limit(limit);
        return inspect(
                key,
                (state, now) -> {
                    long pos = before == null ? state.sequence + 1 : position(state, before);
                    if (before != null) checkEventRetention(state, pos - 1);
                    var page = new ArrayList<PublicEvent>();
                    for (long seq = pos - 1;
                            seq > state.retainedAfter && page.size() < limit;
                            seq--) page.add(readEvent(state, seq));
                    long scanned = page.isEmpty() ? 0 : pos - page.size();
                    return new EventPage(
                            page,
                            cursor(state, scanned),
                            cursor(state, state.sequence),
                            Long.toString(scanned),
                            Long.toString(state.sequence));
                });
    }

    private static PublicEvent readEvent(State state, long sequence) {
        return DurableJson.convert(
                state.tx.get("event:" + positionKey(sequence)), PublicEvent.class);
    }

    private static void checkEventRetention(State state, long position) {
        if (position < state.retainedAfter)
            throw error(DurableException.Code.CURSOR_EXPIRED, "Cursor expired; load a snapshot");
    }

    @Override
    public void pruneEvents(ThreadKey key, String through) {
        change(
                key,
                (state, now) -> {
                    state.scheduleUnchanged = true;
                    prune(state, position(state, through));
                    return null;
                });
    }

    // Session aggregation is a read-side merge. The vector records independent stream positions.
    private static Map<String, State> eventStreams(State catalogue) {
        var streams = new TreeMap<String, State>();
        streams.put("", catalogue);
        for (var registered : catalogue.threads.values()) {
            var key = registered.definition.key();
            streams.put(key.threadId(), relatedThread(catalogue, key));
        }
        return streams;
    }

    private static Map<String, Long> watermarks(Map<String, State> streams) {
        var offsets = new TreeMap<String, Long>();
        streams.forEach(
                (id, state) -> {
                    if (state.sequence != 0) offsets.put(id, state.sequence);
                });
        return offsets;
    }

    private static String aggregateCursor(SessionKey session, Map<String, Long> offsets) {
        return SessionEventCursor.encode(session, offsets);
    }

    private static Map<String, Long> aggregatePosition(
            SessionKey session, String cursor, Map<String, State> streams) {
        var offsets = new TreeMap<String, Long>();
        if (cursor == null) return offsets;
        try {
            var value = SessionEventCursor.decode(session, cursor);
            var fields = value.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                var state = streams.get(entry.getKey());
                var offset = entry.getValue();
                if (state == null
                        || !offset.isIntegralNumber()
                        || !offset.canConvertToLong()
                        || offset.asLong() <= 0
                        || offset.asLong() > state.sequence) throw new IllegalArgumentException();
                offsets.put(entry.getKey(), offset.asLong());
            }
            return offsets;
        } catch (RuntimeException invalid) {
            throw error(DurableException.Code.INVALID, "Invalid Session event cursor");
        }
    }

    private static long total(Map<String, Long> offsets) {
        return offsets.values().stream().mapToLong(Long::longValue).sum();
    }

    @Override
    public Snapshot snapshot(SessionKey key) {
        return inspect(
                key,
                (catalogue, now) -> {
                    var streams = eventStreams(catalogue);
                    var offsets = watermarks(streams);
                    var merged = projection(catalogue);
                    var turns = new ArrayList<TurnView>();
                    for (var stream : streams.values()) {
                        if (stream.thread == null) continue;
                        turns.addAll(snapshotTurns(stream));
                        var local = projection(stream);
                        local.fields()
                                .forEachRemaining(
                                        entry -> {
                                            if (entry.getValue() instanceof ObjectNode part
                                                    && !"session".equals(entry.getKey()))
                                                merged.withObject("/" + entry.getKey())
                                                        .setAll(part);
                                        });
                    }
                    return new Snapshot(
                            key,
                            turns,
                            merged,
                            Long.toString(total(offsets)),
                            aggregateCursor(key, offsets));
                });
    }

    private record StreamEvent(String stream, PublicEvent event) {}

    private static final Comparator<StreamEvent> EVENT_ORDER =
            Comparator.comparingLong((StreamEvent item) -> item.event().occurredAt())
                    .thenComparing(StreamEvent::stream);

    @Override
    public EventPage events(SessionKey key, String after, int limit) {
        return aggregateEvents(key, after, limit, false);
    }

    @Override
    public EventPage eventsBefore(SessionKey key, String before, int limit) {
        return aggregateEvents(key, before, limit, true);
    }

    @Override
    public SessionEventPush sessionEventPush(SessionKey session) {
        var feed = store.sessionEventPush();
        return feed != null
                        && store.snapshot(
                                SessionCommittedLog.key(session), SessionCommittedLog::exists)
                ? feed
                : null;
    }

    private EventPage aggregateEvents(SessionKey key, String crossing, int limit, boolean reverse) {
        limit(limit);
        if (store.sessionEventPush() != null) {
            var page =
                    store.snapshot(
                            SessionCommittedLog.key(key),
                            tx -> SessionCommittedLog.page(tx, key, crossing, limit, reverse));
            if (page != null) return page;
        }
        return inspect(
                key,
                (catalogue, now) -> {
                    var streams = eventStreams(catalogue);
                    var high = watermarks(streams);
                    var offsets =
                            reverse && crossing == null
                                    ? new TreeMap<>(high)
                                    : aggregatePosition(key, crossing, streams);
                    streams.forEach(
                            (id, state) ->
                                    checkEventRetention(state, offsets.getOrDefault(id, 0L)));
                    var order = reverse ? EVENT_ORDER.reversed() : EVENT_ORDER;
                    var ready = new PriorityQueue<>(order);
                    streams.forEach(
                            (id, state) -> {
                                var next = aggregateNext(id, state, offsets, reverse);
                                if (next != null) ready.add(next);
                            });
                    if (reverse && crossing != null && !ready.isEmpty()) {
                        var excluded = ready.remove();
                        long pos = offsets.getOrDefault(excluded.stream(), 0L);
                        checkEventRetention(streams.get(excluded.stream()), pos - 1);
                        advanceAggregate(offsets, excluded.stream(), pos - 1);
                        var next =
                                aggregateNext(
                                        excluded.stream(),
                                        streams.get(excluded.stream()),
                                        offsets,
                                        true);
                        if (next != null) ready.add(next);
                    }
                    if (reverse
                            && crossing != null
                            && ready.isEmpty()
                            && streams.values().stream()
                                    .anyMatch(stream -> stream.retainedAfter > 0))
                        throw error(
                                DurableException.Code.CURSOR_EXPIRED,
                                "Cursor expired; load a snapshot");
                    var page = new ArrayList<PublicEvent>();
                    while (!ready.isEmpty() && page.size() < limit) {
                        var item = ready.remove();
                        var event = item.event();
                        long position = Long.parseLong(event.sequence());
                        if (!reverse) advanceAggregate(offsets, item.stream(), position);
                        String threadId = event.threadId();
                        String type = event.type();
                        JsonNode data = event.data();
                        if ("thread.activity_changed".equals(type)) {
                            var nextActivity = aggregateActivity(streams, offsets);
                            advanceAggregate(offsets, item.stream(), position - 1);
                            var previousActivity = aggregateActivity(streams, offsets);
                            advanceAggregate(offsets, item.stream(), position);
                            if (!nextActivity.equals(previousActivity)) {
                                threadId = null;
                                type = "session.activity_changed";
                                data = DurableJson.value(nextActivity);
                            }
                        }
                        page.add(
                                new PublicEvent(
                                        event.schemaVersion(),
                                        event.eventId(),
                                        key,
                                        threadId,
                                        event.turnId(),
                                        event.runId(),
                                        event.stepId(),
                                        Long.toString(total(offsets)),
                                        aggregateCursor(key, offsets),
                                        event.occurredAt(),
                                        type,
                                        data));
                        if (reverse) advanceAggregate(offsets, item.stream(), position - 1);
                        if (page.size() == limit) break;
                        var next =
                                aggregateNext(
                                        item.stream(),
                                        streams.get(item.stream()),
                                        offsets,
                                        reverse);
                        if (next != null) ready.add(next);
                    }
                    var last = page.isEmpty() ? null : page.get(page.size() - 1);
                    return new EventPage(
                            page,
                            last == null ? aggregateCursor(key, offsets) : last.cursor(),
                            aggregateCursor(key, high),
                            last == null ? Long.toString(total(offsets)) : last.sequence(),
                            Long.toString(total(high)));
                });
    }

    private static SessionActivity aggregateActivity(
            Map<String, State> streams, Map<String, Long> offsets) {
        var pending = new TreeSet<String>();
        boolean exhausted = false;
        for (var entry : offsets.entrySet()) {
            var state = streams.get(entry.getKey());
            if (state.thread == null) continue;
            long position = entry.getValue();
            var activity =
                    position == state.sequence
                            ? state.activity
                            : DurableJson.convert(
                                    state.tx.floor(
                                            "activity:", "activity:" + positionKey(position)),
                                    SessionActivity.class);
            if (activity == null) continue;
            if (activity.phase() == SessionPhase.RUNNING)
                return new SessionActivity(SessionPhase.RUNNING, List.of());
            pending.addAll(activity.interactionIds());
            exhausted |= activity.phase() == SessionPhase.RETRIES_EXHAUSTED;
        }
        if (!pending.isEmpty())
            return new SessionActivity(SessionPhase.REQUIRES_ACTION, List.copyOf(pending));
        return new SessionActivity(
                exhausted ? SessionPhase.RETRIES_EXHAUSTED : SessionPhase.IDLE, List.of());
    }

    private static void advanceAggregate(Map<String, Long> offsets, String stream, long position) {
        if (position == 0) offsets.remove(stream);
        else offsets.put(stream, position);
    }

    private static StreamEvent aggregateNext(
            String id, State state, Map<String, Long> offsets, boolean reverse) {
        long position = offsets.getOrDefault(id, 0L) + (reverse ? 0 : 1);
        return position > state.retainedAfter && position <= state.sequence
                ? new StreamEvent(id, readEvent(state, position))
                : null;
    }

    @Override
    public void pruneEvents(SessionKey key, String through) {
        change(
                key,
                (catalogue, now) -> {
                    var streams = eventStreams(catalogue);
                    var offsets = aggregatePosition(key, through, streams);
                    for (var entry : streams.entrySet()) {
                        var state = entry.getValue();
                        prune(state, offsets.getOrDefault(entry.getKey(), 0L));
                        if (state == catalogue) continue;
                        state.scheduleUnchanged = true;
                        save(state);
                    }
                    return null;
                });
    }

    private static void prune(State state, long position) {
        if (position < state.retainedAfter) return;
        for (long seq = state.retainedAfter + 1; seq <= position; seq++)
            state.tx.put("event:" + positionKey(seq), null);
        state.retainedAfter = position;
        String stream = state.thread == null ? "" : state.thread.definition.key().threadId();
        state.tx.pruneSessionEvents(state.session.key(), stream, position);
    }

    public record CheckpointRecord(
            CheckpointMetadata metadata,
            JsonNode content,
            String branch,
            long journalPosition,
            long resourcePosition,
            long journalAnchor) {}

    private static String checkpointSeal(long position) {
        return "checkpoint-sealed:" + positionKey(position);
    }

    private static void sealCheckpoint(State state, long position) {
        state.threadTx.put(checkpointSeal(position), DurableJson.value(true));
    }

    private static CheckpointRecord checkpointRecord(State state, long position) {
        if (position < 1 || position > state.thread.checkpointPosition)
            throw error(DurableException.Code.NOT_FOUND, "Checkpoint not found");
        return DurableJson.convert(
                state.threadTx.get("checkpoint-history:" + positionKey(position)),
                CheckpointRecord.class);
    }

    @Override
    public List<CheckpointMetadata> checkpoints(ThreadKey session, long after, int limit) {
        return checkpointPage(session, after, limit, false, (s, record) -> record.metadata());
    }

    @Override
    public List<CheckpointCandidate> checkpointHistory(ThreadKey key, long after, int limit) {
        return checkpointPage(
                key,
                after,
                limit,
                true,
                (s, record) -> {
                    var metadata = record.metadata();
                    boolean settled =
                            s.threadTx.get(checkpointSeal(Long.parseLong(metadata.position())))
                                    != null;
                    var definition = s.thread.definition;
                    CheckpointEligibility eligibility;
                    if (s.thread.delegationPolicy != null)
                        eligibility = CheckpointEligibility.RESTRICTED;
                    else if (!settled) eligibility = CheckpointEligibility.UNSETTLED;
                    else if (!metadata.matches(definition))
                        eligibility = CheckpointEligibility.INCOMPATIBLE_BINDING;
                    else eligibility = CheckpointEligibility.CANDIDATE;
                    return new CheckpointCandidate(metadata, settled, eligibility);
                });
    }

    private <T> List<T> checkpointPage(
            ThreadKey session,
            long after,
            int limit,
            boolean includeSeals,
            BiFunction<State, CheckpointRecord, T> select) {
        limit(limit);
        return inspect(
                session,
                (s, n) -> {
                    if (after < 0 || after > s.thread.checkpointPosition)
                        throw error(DurableException.Code.INVALID, "Invalid checkpoint position");
                    int count = (int) Math.min(limit, s.thread.checkpointPosition - after);
                    var prefix = threadDataPrefix(session);
                    var parts = new ArrayList<String>();
                    for (int offset = 1; offset <= count; offset++) {
                        parts.add(prefix + "checkpoint-history:" + positionKey(after + offset));
                        if (includeSeals) parts.add(prefix + checkpointSeal(after + offset));
                    }
                    s.tx.prefetch(parts);
                    var page = new ArrayList<T>();
                    for (int offset = 1; offset <= count; offset++)
                        page.add(select.apply(s, checkpointRecord(s, after + offset)));
                    return List.copyOf(page);
                });
    }

    @Override
    public CheckpointView checkpoint(ThreadKey session, long position) {
        var view =
                inspect(
                        session,
                        (s, n) -> {
                            if (s.thread.delegationPolicy != null)
                                throw error(
                                        DurableException.Code.CONFLICT,
                                        "Restricted delegated checkpoints cannot be restored or"
                                                + " forked");
                            var record = checkpointRecord(s, position);
                            return new CheckpointView(
                                    s.thread.definition,
                                    record.metadata(),
                                    record.content(),
                                    record.journalPosition(),
                                    s.threadTx.get(checkpointSeal(position)) != null,
                                    record.journalAnchor());
                        });
        return new CheckpointView(
                view.definition(),
                view.metadata(),
                readContent(session.session(), view.checkpoint()),
                view.journalPosition(),
                view.settled(),
                view.journalAnchor());
    }

    @Override
    public List<JsonNode> checkpointJournal(
            ThreadKey session, long position, long after, int limit) {
        limit(limit);
        var stored =
                inspect(
                        session,
                        (s, n) -> {
                            var record = checkpointRecord(s, position);
                            if (after < 0 || after > record.journalPosition())
                                throw error(
                                        DurableException.Code.INVALID, "Invalid journal position");
                            var page = new ArrayList<JsonNode>();
                            for (long i = after + 1;
                                    i <= record.journalPosition() && page.size() < limit;
                                    i++)
                                page.add(
                                        s.threadTx.get(
                                                "journal:"
                                                        + record.branch()
                                                        + ":"
                                                        + positionKey(i)));
                            return List.copyOf(page);
                        });
        return stored.stream().map(value -> readContent(session.session(), value)).toList();
    }

    @Override
    public CommitReceipt restore(Restoration restore) {
        DurableProtocol.validate("restoration", restore);
        var thread = restore.target().key();
        var session = thread.session();
        String digest = DurableJson.hash(restore);
        var content = storeContent(session, restore.checkpoint());
        var journal =
                restore.journal().stream()
                        .map(entry -> storeContent(session, entry, true))
                        .toList();
        var resources =
                restore.resources().stream()
                        .map(
                                value ->
                                        new SessionResources.Value(
                                                value.namespace(),
                                                value.key(),
                                                storeContent(session, value.value()),
                                                value.version()))
                        .toList();
        String receiptKey = "restore:" + DurableJson.hash(restore.requestId());
        return store.transaction(
                session.storageKey(),
                tx -> {
                    State existing = decode(tx.get(""));
                    State catalogue;
                    if (existing == null) {
                        if (!restore.createSession())
                            throw error(DurableException.Code.NOT_FOUND, "Session not found");
                        var specification =
                                new SessionSpec(session, restore.target().binding(), null);
                        catalogue = createState(specification, DurableJson.hash(specification), tx);
                    } else {
                        catalogue = attach(existing, tx);
                        if (!session.equals(catalogue.session.key()))
                            throw error(DurableException.Code.CONFLICT, "Session key mismatch");
                        if (restore.createSession()
                                && threadTransaction(tx.scope(thread.storageKey()), thread)
                                                .get(receiptKey)
                                        == null)
                            throw error(
                                    DurableException.Code.CONFLICT,
                                    "Fork destination Session already exists");
                    }
                    State s = openThread(catalogue, restore.target());
                    var old = s.threadTx.get(receiptKey);
                    if (old != null) {
                        var receipt = DurableJson.convert(old, CommitReceipt.class);
                        equal(receipt.digest(), digest, "Restoration identity changed");
                        return receipt;
                    }
                    requireOpen(s.session.status(), "Session");
                    requireOpen(s.thread.status, "Thread");
                    if (!s.thread.definition.equals(restore.target()))
                        throw error(
                                DurableException.Code.INCOMPATIBLE,
                                "Restoration definition differs");
                    if (s.thread.checkpointPosition != restore.expectedPosition()
                            || current(s) != null)
                        throw error(
                                DurableException.Code.CONFLICT,
                                "Restoration requires the expected idle target");
                    s.thread.epoch++;
                    s.thread.journalBranch = DurableJson.hash(List.of(restore.requestId(), digest));
                    s.thread.journalPosition = 0;
                    s.thread.journalCommitId = null;
                    s.thread.replayAfter = 0;
                    s.thread.resourcePosition = 0;
                    String resourceAfter = null;
                    while (true) {
                        var keys = s.threadTx.keys("resource:", resourceAfter, 1000);
                        for (var key : keys) {
                            resourceAfter = key;
                            s.threadTx.put(key, null);
                        }
                        if (keys.size() < 1000) break;
                    }
                    for (var resource : resources) {
                        var baseline =
                                new SessionResources.Value(
                                        resource.namespace(),
                                        resource.key(),
                                        resource.value(),
                                        ++s.thread.resourcePosition);
                        s.threadTx.put(
                                resourceKey(baseline.namespace(), baseline.key()),
                                DurableJson.value(baseline));
                        s.threadTx.put(
                                "resource-history:"
                                        + s.thread.journalBranch
                                        + ":"
                                        + positionKey(s.thread.resourcePosition),
                                DurableJson.value(baseline));
                    }
                    for (var entry : journal)
                        s.threadTx.put(
                                "journal:"
                                        + s.thread.journalBranch
                                        + ":"
                                        + positionKey(++s.thread.journalPosition),
                                entry);
                    s.thread.checkpointMetadata =
                            new CheckpointMetadata(
                                    "1",
                                    s.thread.definition.harness(),
                                    s.thread.definition.definitionVersion(),
                                    s.thread.definition.stateVersion(),
                                    Long.toString(++s.thread.checkpointPosition),
                                    DurableJson.hash(restore.checkpoint()));
                    s.thread.checkpointResourcePosition = s.thread.resourcePosition;
                    s.thread.checkpointJournalAnchor = 0;
                    s.threadTx.put("checkpoint", content);
                    s.threadTx.put(
                            "checkpoint-history:" + positionKey(s.thread.checkpointPosition),
                            DurableJson.value(
                                    new CheckpointRecord(
                                            s.thread.checkpointMetadata,
                                            content,
                                            s.thread.journalBranch,
                                            s.thread.journalPosition,
                                            s.thread.resourcePosition,
                                            0)));
                    sealCheckpoint(s, s.thread.checkpointPosition);
                    append(
                            s,
                            null,
                            new EventInput(
                                    "restored:"
                                            + DurableJson.hash(
                                                    List.of(thread, restore.requestId())),
                                    "checkpoint.restored",
                                    DurableJson.value(
                                            Map.of(
                                                    "position",
                                                    s.thread.checkpointPosition,
                                                    "requestId",
                                                    restore.requestId()))));
                    var receipt =
                            new CommitReceipt(
                                    restore.requestId(),
                                    digest,
                                    s.thread.checkpointPosition,
                                    cursor(s, s.sequence),
                                    false);
                    s.threadTx.put(receiptKey, DurableJson.value(receipt));
                    save(s);
                    save(catalogue);
                    return receipt;
                });
    }

    private static EventInput withRunInterrupts(State state, TurnData turn, EventInput end) {
        if (turn.cancel || turn.status == TurnStatus.PAUSING || turn.status == TurnStatus.PAUSED)
            return end;
        var answered =
                turn.signals.values().stream()
                        .filter(signal -> !turn.withdrawn.contains(signal.id()))
                        .map(Signal::key)
                        .collect(Collectors.toSet());
        var interrupts =
                turn.pendingInteractions.stream()
                        .map(state.interactions::get)
                        .filter(view -> end.runId().equals(view.path("runId").asText()))
                        .filter(view -> !view.path("automatic").asBoolean())
                        .filter(view -> !answered.contains(view.path("key").asText()))
                        .toList();
        if (interrupts.isEmpty()) return end;
        var data = (ObjectNode) end.data().deepCopy();
        data.set("interrupts", DurableJson.value(interrupts));
        return new EventInput(end.eventId(), end.type(), data, end.runId(), end.stepId());
    }

    private static JsonNode lifecycle(TurnData turn) {
        ObjectNode data =
                (ObjectNode)
                        DurableJson.value(Map.of("revision", turn.revision, "attempt", turn.epoch));
        data.set("waiting", DurableJson.value(turn.waiting));
        data.put("error", turn.error);
        return data;
    }

    private static void appendSessionLifecycle(State state, String action) {
        String type = "session." + action;
        append(state, null, new EventInput(type, type, DurableJson.value(state.session)));
    }

    private static void appendThreadLifecycle(State state, String action) {
        String type = "thread." + action;
        append(
                state,
                null,
                new EventInput(
                        type + ":" + DurableJson.hash(state.thread.definition.key()),
                        type,
                        DurableJson.value(state.thread.view())));
    }

    private static void append(State s, TurnData r, EventInput input) {
        String threadId =
                r != null
                        ? r.threadId
                        : s.thread == null ? null : s.thread.definition.key().threadId();
        append(s, r, input, threadId);
    }

    private static void append(State s, TurnData r, EventInput input, String threadId) {
        DurableProtocol.validate("eventInput", input);
        if (input.runId() != null) {
            if (r == null) throw error(DurableException.Code.INVALID, "Run event requires a Turn");
            var records = invocations(s, r);
            records.run(input.runId());
            if (input.stepId() != null) records.step(input.runId(), input.stepId());
        }
        String digest = DurableJson.hash(List.of(r == null ? "" : r.id, input));
        String old = s.eventDigests.get(input.eventId());
        if (old != null) {
            equal(old, digest, "Event identity changed");
            return;
        }
        s.eventDigests.put(input.eventId(), digest);
        if (r != null && r.parent != null && "x.remote-subagent.progress".equals(input.type())) {
            DurableProtocol.validate("remoteJobProgress", input.data());
            r.remoteJobProgress = DurableJson.convert(input.data(), RemoteJobProgress.class);
        }
        if (r != null && r.epoch > 0) {
            switch (input.type()) {
                case "turn.started",
                        "turn.waiting",
                        "turn.resumed",
                        "turn.paused",
                        "turn.pause_requested",
                        "turn.cancel_requested",
                        "turn.cancelled",
                        "turn.succeeded" ->
                        s.activityChanged = true;
                case "interaction.requested",
                        "interaction.resolved",
                        "signal.accepted",
                        "signal.withdrawn" ->
                        s.activityChanged |= waitsForInteraction(r);
                case "turn.failed" -> {
                    s.activityChanged = true;
                    s.retriesExhausted = r.recovery != null && !r.recovery.retryAllowed();
                }
                default -> {}
            }
        }
        long seq = ++s.sequence;
        long occurredAt = s.tx.now();
        var event =
                new PublicEvent(
                        "1",
                        input.eventId(),
                        s.session.key(),
                        threadId,
                        r == null ? null : r.id,
                        input.runId(),
                        input.stepId(),
                        Long.toString(seq),
                        cursor(s, seq),
                        occurredAt,
                        input.type(),
                        DurableJson.copy(input.data()));
        s.tx.put("event:" + positionKey(seq), DurableJson.value(event));
        s.tx.appendSessionEvent(
                s.thread == null ? "" : s.thread.definition.key().threadId(), event);
        project(s, input, r == null ? null : r.id, Long.toString(seq), occurredAt);
    }

    private static ObjectNode projection(State s) {
        var result = EventProjection.empty();
        result.set("session", DurableJson.value(s.session));
        if (s.thread != null)
            result.withObject("/threads")
                    .set(s.thread.definition.key().threadId(), DurableJson.value(s.thread.view()));
        s.messages.forEach((k, v) -> result.withObject("/messages").set(k, v));
        s.projectedTools.forEach((k, v) -> result.withObject("/tools").set(k, v));
        s.artifacts.forEach((k, v) -> result.withObject("/artifacts").set(k, v));
        s.interactions.forEach(
                (k, v) -> result.withObject("/interactions").set(k, Interaction.publicView(v)));
        s.projectedSignals.forEach((k, v) -> result.withObject("/signals").set(k, v));
        return result;
    }

    private static void project(
            State s, EventInput event, String turnId, String sequence, long occurredAt) {
        var data = event.data();
        String category;
        String id;
        TransactionMap<JsonNode> records;
        if (VerificationView.EVENT_TYPE.equals(event.type())) {
            var turn = requireTurn(s, turnId);
            var check = DurableJson.convert(data, VerificationView.class);
            var criterion =
                    DurableJson.hash(
                            List.of(
                                    check.taskId(),
                                    check.contractVersion(),
                                    check.subjectVersion(),
                                    check.requirementId()));
            turn.verifications.put(criterion, check);
            return;
        } else if ("turn.converted".equals(event.type())) {
            category = "messages";
            id = data.path("message").path("messageId").asText();
            records = s.messages;
        } else if (event.type().equals("message.completed")) {
            String messageId = event.data().path("messageId").asText();
            if (!s.messages.containsKey(messageId))
                s.tx.put(
                        "message-order:" + positionKey(Long.parseLong(sequence)),
                        DurableJson.value(messageId));
            category = "messages";
            id = data.path("messageId").asText();
            records = s.messages;
        } else if (event.type().startsWith("tool.")) {
            category = "tools";
            id = EventProjection.toolId(requireTurn(s, turnId).threadId, turnId, data);
            records = s.projectedTools;
        } else if (event.type().startsWith("signal.")) {
            category = "signals";
            id = data.path("id").asText();
            records = s.projectedSignals;
        } else if (event.type().startsWith("interaction.")) {
            category = "interactions";
            id = data.path("id").asText();
            records = s.interactions;
        } else if (event.type().equals("artifact.published")) {
            category = "artifacts";
            id = data.path("artifactId").asText();
            records = s.artifacts;
        } else return;
        var view = EventProjection.empty();
        var old = records.get(id);
        if (old != null) view.withObject("/" + category).set(id, old);
        String threadId =
                turnId == null
                        ? (s.thread == null ? null : s.thread.definition.key().threadId())
                        : requireTurn(s, turnId).threadId;
        EventProjection.apply(view, event, threadId, turnId, sequence, occurredAt);
        JsonNode projected = view.path(category).get(id);
        records.put(id, projected);
        if (records == s.projectedTools
                && old == null
                && requireTurn(s, turnId).toolProjectionsIndexed) {
            s.tx.put(
                    TransactionMap.partKey(turnDetailPrefix(turnId) + "tool-index:", id),
                    DurableJson.value(id));
        }
        if (records == s.interactions && turnId != null) {
            var pending = requireTurn(s, turnId).pendingInteractions;
            if ("pending".equals(projected.path("status").asText())) pending.add(id);
            else pending.remove(id);
        }
        if (category.equals("messages") && old == null && threadId != null)
            threadTransaction(s.tx, new ThreadKey(s.session.key(), threadId))
                    .put(
                            "message-order:" + positionKey(Long.parseLong(sequence)),
                            DurableJson.value(id));
    }

    @Override
    public List<ThreadSpec> ready(List<HarnessSelector> harnesses, int limit) {
        return ready(null, harnesses, limit);
    }

    @Override
    public List<ThreadSpec> ready(SessionKey session, List<HarnessSelector> harnesses, int limit) {
        limit(limit);
        var candidates = new ArrayList<RecordStore.Work>();
        for (var selector : harnesses.stream().distinct().toList()) {
            String queue = readyQueue(selector);
            candidates.addAll(
                    session == null
                            ? store.ready(queue, limit)
                            : readyInSession(queue, session, limit));
        }
        return candidates.stream()
                .sorted(Comparator.comparingLong(RecordStore.Work::readyAt))
                .map(work -> DurableJson.convert(work.value(), ThreadSpec.class))
                .distinct()
                .limit(limit)
                .toList();
    }

    private List<RecordStore.Work> readyInSession(String queue, SessionKey session, int limit) {
        var keys =
                store.snapshot(
                        session.storageKey(),
                        tx -> {
                            var state = decode(tx.get(""));
                            return state == null
                                    ? List.<ThreadKey>of()
                                    : attach(state, tx).threads.values().stream()
                                            .map(thread -> thread.definition.key())
                                            .toList();
                        });
        return keys.stream()
                .flatMap(key -> store.ready(queue, key.storageKey(), limit).stream())
                .sorted(Comparator.comparingLong(RecordStore.Work::readyAt))
                .limit(limit)
                .toList();
    }

    private static String readyQueue(HarnessSelector selector) {
        return selector.definitionVersion() == null
                ? "thread:" + selector.harness()
                : "thread-version:" + DurableJson.hash(selector);
    }

    private static TurnView view(State s, TurnData r) {
        return new TurnView(
                new ThreadKey(s.session.key(), r.threadId),
                r.id,
                r.status,
                r.revision,
                r.inputRevision,
                submissionMessageId(r),
                r.cancel,
                DurableJson.copy(r.output),
                r.error,
                r.waiting,
                r.recovery,
                r.parent);
    }

    private static TurnData requireTurn(State s, String id) {
        return requireTurn(s, id, s.thread == null ? null : s.thread.definition.key().threadId());
    }

    private static TurnData lookupTurn(State state, String id) {
        var head = state.thread == null ? null : state.thread.head;
        return head != null && head.id.equals(id) ? head : state.turns.get(id);
    }

    private static TurnData requireTurn(State s, String id, String threadId) {
        TurnData r = lookupTurn(s, id);
        if (r == null || (threadId != null && !threadId.equals(r.threadId)))
            throw error(DurableException.Code.NOT_FOUND, "Turn not found in this Thread");
        if (!(r.tools instanceof TransactionMap)) {
            String prefix = turnDetailPrefix(id);
            var tools = new TransactionMap<>(s.tx, prefix + "tool:", ToolData.class);
            var signals = new TransactionMap<>(s.tx, prefix + "signal:", Signal.class);
            var receipts = new TransactionMap<>(s.tx, prefix + "receipt:", CommitReceipt.class);
            var verifications =
                    new TransactionMap<>(s.tx, prefix + "verification:", VerificationView.class);
            r.tools = tools;
            r.signals = signals;
            r.receipts = receipts;
            r.verifications = verifications;
            s.details.addAll(List.of(tools, signals, receipts, verifications));
        }
        return r;
    }

    private static String turnDetailPrefix(String id) {
        return "turn-data:" + DurableJson.hash(id) + ":";
    }

    private static ToolData requireTool(TurnData r, String id) {
        ToolData t = r.tools.get(id);
        if (t == null) throw error(DurableException.Code.NOT_FOUND, "Tool not found");
        return t;
    }

    private static TurnData owned(State s, Lease lease, long now) {
        TurnData r = requireTurn(s, lease.turnId());
        if (r != s.thread.head
                || !Objects.equals(r.owner, lease.owner())
                || r.epoch != lease.epoch()
                || r.expiresAt <= now
                || r.status.terminal())
            throw error(DurableException.Code.FENCED, "Execution ownership expired or changed");
        return r;
    }

    public static String executionId(ThreadKey key, String turnId, String callId) {
        return "exec_" + DurableJson.hash(List.of(key, turnId, callId));
    }

    private static String eventScope(State state) {
        return state.execution == null
                ? state.session.key().storageKey()
                : state.execution.definition.key().storageKey();
    }

    private static String cursor(State s, long seq) {
        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(
                        ("2:" + eventScope(s) + ":" + seq).getBytes(StandardCharsets.UTF_8));
    }

    private static long position(State s, String cursor) {
        if (cursor == null || cursor.isEmpty()) return 0;
        try {
            String decoded =
                    new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            String prefix = "2:" + eventScope(s) + ":";
            if (!decoded.startsWith(prefix)) throw new IllegalArgumentException();
            long pos = Long.parseLong(decoded.substring(prefix.length()));
            if (pos < 0 || pos > s.sequence) throw new IllegalArgumentException();
            return pos;
        } catch (IllegalArgumentException e) {
            throw error(DurableException.Code.INVALID, "Invalid or foreign event cursor");
        }
    }

    private static long positive(Duration d) {
        if (d == null || d.isNegative() || d.toMillis() <= 0)
            throw error(DurableException.Code.INVALID, "Positive lease required");
        return d.toMillis();
    }

    private static void limit(int n) {
        if (n < 1 || n > 1000) throw error(DurableException.Code.INVALID, "Limit must be 1..1000");
    }

    private static void equal(String a, String b, String message) {
        if (!Objects.equals(a, b)) throw error(DurableException.Code.CONFLICT, message);
    }

    private static DurableException error(DurableException.Code c, String m) {
        return new DurableException(c, m);
    }
}
