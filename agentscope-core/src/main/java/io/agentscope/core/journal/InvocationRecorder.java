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
package io.agentscope.core.journal;

import io.agentscope.core.agent.AgentExecutionPosition;
import io.agentscope.core.agent.RunOutcome;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.CustomEvent;
import io.agentscope.core.event.ExternalExecutionResultEvent;
import io.agentscope.core.event.RequireExternalExecutionEvent;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.event.ToolCallDeltaEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.UserConfirmResultEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.util.JsonUtils;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import jdk.jfr.Enabled;
import jdk.jfr.Event;
import jdk.jfr.EventType;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Per-execution ordered acceptance and acknowledged checkpoints. Buffer retained on failure. */
public final class InvocationRecorder {
    public static final String CONTEXT_KEY = "agentscope.journal.recorder";
    public static final String PARENT_KEY = "agentscope.journal.parent";
    public static final String SESSION_SEQ_KEY = "agentscope.session.seq";
    private final AtomicBoolean exporting = new AtomicBoolean();

    /** A commit arrived while a drain was running and must not be dropped. */
    private final AtomicBoolean exportRequested = new AtomicBoolean();

    /** Consecutive export drain failures, used for bounded backoff. */
    private final AtomicInteger exportFailures = new AtomicInteger();

    /** A backoff redrive is already waiting; further failures must not stack another one. */
    private final AtomicBoolean exportRetryScheduled = new AtomicBoolean();

    private static final int EXPORT_MAX_RETRIES = 5;
    private static final Duration LEASE = Duration.ofMinutes(2);
    private final ThreadJournal log;
    private final ThreadJournal.Writer writer;
    private final String runId;
    private final String turnId;
    private final List<JournalEvent> pending = new ArrayList<>();
    private long durableSeq;
    private int pendingBytes;
    private Throwable failure;
    private boolean closed;
    private boolean bufferedStartup;
    private BooleanSupplier startupCommitWorker = () -> false;
    private RunOutcome resultOutcome;
    private String resultJson;
    private String stepId;
    private String stepPhase;
    private String stepSource;
    private String interruptedStep;
    private AgentExecutionPosition executionPosition = new AgentExecutionPosition(0, 0);
    private AgentExecutionPosition previousPosition;
    private String batchId;
    private final ReentrantLock writerLock = new ReentrantLock();
    private final AtomicBoolean renewing = new AtomicBoolean();
    private long acceptedVersion;
    private long flushedVersion;
    private Mono<Void> flushing;
    private Disposable delayedFlush;
    private final Map<String, String> actionIds = new ConcurrentHashMap<>();
    private final Map<String, String> messageModelCalls = new ConcurrentHashMap<>();
    private String previousState;
    private String emittedState;
    private String pendingModelCallId;
    private String previousPendingModelCallId;
    private String modelAnswerId;
    private String previousModelAnswerId;
    private final String modelContinuationTurnId;
    private List<String> previousMessages = List.of();
    private final Set<String> recordedMessages = new HashSet<>();
    private final Set<String> inputMessages = new HashSet<>();
    private final Disposable heartbeat;
    private final JournalProjection initial;
    private final JournalExporter exporter;

    /** Identity of the last checkpoint written, chained through {@code parentCheckpointId}. */
    private String lastCheckpointId;

    /** Staged startup checkpoint that can be relocated within the uncommitted startup batch. */
    private long startupCheckpointSeq = -1;

    private String startupCheckpointId;
    private String startupCheckpointEventId;
    private String startupCheckpointParentId;

    private static final Logger LOGGER = LoggerFactory.getLogger(InvocationRecorder.class);

    public InvocationRecorder(ThreadJournal log, String turnId) {
        this(log, turnId, null);
    }

    public InvocationRecorder(ThreadJournal log, String turnId, JournalExportSink sink) {
        this(log, turnId, UUID.randomUUID().toString(), sink);
    }

    public InvocationRecorder(
            ThreadJournal log, String turnId, String runId, JournalExportSink sink) {
        this.runId = Objects.requireNonNull(runId, "runId");
        if (runId.isBlank() || (turnId != null && turnId.isBlank()))
            throw new IllegalArgumentException("Run and turn IDs must not be blank");
        this.exporter = (sink == null || log.ownsExport()) ? null : new JournalExporter(log, sink);
        if (sink != null) log.registerExportSink(sink);
        this.log = log;
        this.turnId = turnId;
        this.writer = log.acquire(runId, LEASE);
        try {
            var history = new InvocationHistory(turnId);
            long recoveryAfter = log.recoveryPosition();
            var latestCheckpoint = new JournalEvent[1];
            var earlierCheckpoint = new boolean[1];
            initial =
                    JournalProjection.read(
                            log,
                            event -> {
                                if (runId.equals(event.executionRunId()))
                                    throw new JournalException(
                                            "Run ID already used; prepare a new execution to"
                                                    + " resume");
                                history.accept(event);
                                if (recoveryAfter > 0 && event.seq() == recoveryAfter + 1) {
                                    var baseline = log.materialize(event).data().get("stateJson");
                                    if (!(baseline instanceof String state))
                                        throw new JournalException(
                                                "Recovery baseline lacks native state");
                                    AgentState.fromJsonString(state).getContext().stream()
                                            .map(Msg::getId)
                                            .forEach(recordedMessages::add);
                                }
                                if ("state/checkpoint".equals(event.type())) {
                                    if (latestCheckpoint[0] != null) earlierCheckpoint[0] = true;
                                    latestCheckpoint[0] = event;
                                }
                                for (var message : ThreadHistory.messages(log, event))
                                    recordedMessages.add(message.getId());
                            });
            if (latestCheckpoint[0] != null) {
                var data = history.checkpointData(latestCheckpoint[0]);
                if (data.get("checkpointId") instanceof String id) lastCheckpointId = id;
                else if (earlierCheckpoint[0])
                    lastCheckpointId =
                            findLastCheckpointId(log, recoveryAfter, latestCheckpoint[0].seq());
            }
            history.resolve();
            // Message identities and the checkpoint chain come from the checkpoint state itself,
            // already read above; no pre-anchor journal scan is required.
            durableSeq = initial.asOfSeq();
            if (!initial.uncertainToolCalls().isEmpty())
                throw new JournalException(
                        "Explicit reconciliation required for unknown tool outcomes: "
                                + initial.uncertainToolCalls());
            previousState = initial.stateJson();
            emittedState = previousState;
            pendingModelCallId = history.pendingModelCallId;
            previousPendingModelCallId = pendingModelCallId;
            modelAnswerId = history.modelAnswerId;
            previousModelAnswerId = modelAnswerId;
            modelContinuationTurnId = history.modelContinuationTurnId;
            boolean continuing = history.continues(initial);
            interruptedStep = continuing ? history.interruptedStep : null;
            if (continuing && initial.executionPosition() != null) {
                executionPosition = initial.executionPosition();
                previousPosition = executionPosition;
            }
            if (previousState != null) {
                var restored = initial.restore();
                previousMessages = messageJson(restored);
                if (log.recoveryPosition() > 0)
                    restored.getContext().forEach(message -> recordedMessages.add(message.getId()));
            }
        } catch (RuntimeException e) {
            log.release(writer);
            throw e;
        }
        // Lease renewal is independent of dirty data and never runs on model-request workers.
        heartbeat =
                JournalSchedulers.timer()
                        .schedulePeriodically(this::renewLater, 30, 30, TimeUnit.SECONDS);
    }

    /** Reads committed invocation boundaries; absent Turn IDs never establish continuity. */
    private static final class InvocationHistory {
        private final String turnId;
        private String latestRun;
        private String latestTurn;
        private boolean finished;
        private String interruptedStep;
        private String pendingModelCallId;
        private String modelAnswerId;
        private String modelContinuationTurnId;
        private JournalEvent lastCheckpoint;
        private Map<String, Object> lastCheckpointData;

        private InvocationHistory(String turnId) {
            this.turnId = turnId;
        }

        private Map<String, Object> checkpointData(JournalEvent event) {
            if (lastCheckpoint == event) {
                if (lastCheckpointData == null) lastCheckpointData = event.data();
                return lastCheckpointData;
            }
            return event.data();
        }

        private void resolve() {
            if (lastCheckpoint == null) return;
            var data = checkpointData(lastCheckpoint);
            pendingModelCallId = (String) data.get("pendingModelCallId");
            modelAnswerId = (String) data.get("modelAnswerId");
            lastCheckpoint = null;
            lastCheckpointData = null;
        }

        private void accept(JournalEvent event) {
            String type = event.type();
            if (Set.of("state/initialized", "state/restored").contains(type)) {
                latestRun = null;
                latestTurn = null;
                interruptedStep = null;
                finished = true;
                pendingModelCallId = null;
                modelAnswerId = null;
                modelContinuationTurnId = null;
                lastCheckpoint = null;
                lastCheckpointData = null;
                return;
            }
            if ("state/checkpoint".equals(type)) {
                lastCheckpoint = event;
                lastCheckpointData = null;
                modelContinuationTurnId = event.turnId();
                return;
            }
            if ("run/start".equals(type)) {
                if (turnId == null && (finished || event.turnId() != null)) interruptedStep = null;
                latestRun = event.executionRunId();
                latestTurn = event.turnId();
                finished = false;
                return;
            }
            boolean belongs =
                    turnId != null
                            ? turnId.equals(event.turnId())
                            : latestRun != null
                                    && latestTurn == null
                                    && latestRun.equals(event.executionRunId());
            if (!belongs) return;
            if ("step/start".equals(type)) {
                interruptedStep = (String) event.data().get("stepId");
            } else if ("step/end".equals(type)) {
                if (Set.of("completed", "continued").contains(event.data().get("status")))
                    interruptedStep = null;
            } else if ("run/end".equals(type)
                    && Objects.equals(latestRun, event.executionRunId())) {
                var data = event.data();
                finished =
                        Set.of("completed", "cancelled").contains(data.get("status"))
                                || "MAX_ITERATIONS".equals(data.get("reason"))
                                || "ALL_TOOLS_DENIED".equals(data.get("reason"));
                if (turnId == null && finished) interruptedStep = null;
            }
        }

        private boolean continues(JournalProjection projection) {
            return turnId != null
                    ? turnId.equals(projection.positionTurnId())
                    : latestRun != null
                            && latestTurn == null
                            && !finished
                            && latestRun.equals(projection.positionRunId());
        }
    }

    private void renewLater() {
        synchronized (this) {
            if (closed || failure != null || !renewing.compareAndSet(false, true)) return;
        }
        try {
            JournalSchedulers.leases()
                    .schedule(
                            () -> {
                                try {
                                    if (!writerLock.tryLock())
                                        return; // A commit already validates/renews this writer.
                                    try {
                                        synchronized (this) {
                                            if (closed || failure != null) return;
                                        }
                                        log.renew(writer, LEASE);
                                    } finally {
                                        writerLock.unlock();
                                    }
                                } catch (Throwable error) {
                                    failed(error);
                                } finally {
                                    renewing.set(false);
                                }
                            });
        } catch (RuntimeException rejected) {
            renewing.set(false);
            failed(rejected);
        }
    }

    private synchronized void failed(Throwable error) {
        if (failure == null) failure = error;
    }

    // Called under the short recorder monitor; at most one delayed dirty notification exists.
    private void scheduleFlush() {
        if (delayedFlush != null) return;
        delayedFlush =
                JournalSchedulers.timer()
                        .schedule(
                                () -> {
                                    synchronized (this) {
                                        delayedFlush = null;
                                        if (closed
                                                || failure != null
                                                || bufferedStartup
                                                || pending.isEmpty()) return;
                                    }
                                    flush().subscribe(ignored -> {}, this::failed);
                                },
                                1,
                                TimeUnit.SECONDS);
    }

    private void cancelDelayedFlush() {
        if (delayedFlush != null) delayedFlush.dispose();
        delayedFlush = null;
    }

    public static InvocationRecorder from(RuntimeContext rc) {
        return rc != null && rc.get(CONTEXT_KEY) instanceof InvocationRecorder recorder
                ? recorder
                : null;
    }

    /** Parent completion is accepted only while that parent's writer is still active. */
    public void recordIfOpen(String type, Object payload) {
        writerLock.lock();
        try {
            synchronized (this) {
                if (closed) return;
            }
            recordNow(type, payload);
        } finally {
            writerLock.unlock();
        }
    }

    public Set<String> acceptedMessageIds() {
        return Set.copyOf(recordedMessages);
    }

    public JournalProjection initial() {
        return initial;
    }

    /**
     * Seeds an empty main Thread from state written by an AgentScope 2.0 AgentStateStore. The
     * baseline is committed with the invocation start, so a crash cannot leave a partial import.
     */
    public synchronized void importBaseline(AgentState state, String source, long sourceVersion) {
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(source, "source");
        if (initial.stateJson() != null
                || pending.stream()
                        .anyMatch(
                                event ->
                                        event.type().equals("migration/baseline")
                                                || event.type().equals("state/initialized")))
            throw new JournalException("Thread already has a state baseline");
        append(
                "migration/baseline",
                Map.of(
                        "stateJson",
                        state.toJson(),
                        "source",
                        source,
                        "sourceVersion",
                        sourceVersion));
    }

    public String runId() {
        return runId;
    }

    public String turnId() {
        return turnId;
    }

    /** The active Step, or null outside a recorded reasoning/acting/finalization boundary. */
    public synchronized String stepId() {
        return stepId;
    }

    public synchronized long durableSeq() {
        return durableSeq;
    }

    private void check() {
        if (closed) throw new JournalException("Session recorder closed");
        if (failure != null) throw new JournalException("Session persistence failed", failure);
    }

    public synchronized long append(String type, Object payload) {
        return append(type, payload, true);
    }

    public synchronized long append(String type, Object payload, boolean required) {
        check();
        if (payload instanceof Map<?, ?> data) {
            if (type.equals("model/chunk") && data.get("chunk") instanceof ChatResponse chunk)
                messageModelCalls.put(chunk.getId(), String.valueOf(data.get("modelCallId")));
            Object message = data.get("message");
            String messageId =
                    message instanceof Msg msg
                            ? msg.getId()
                            : message instanceof Map<?, ?> map
                                    ? String.valueOf(map.get("id"))
                                    : null;
            if (messageId != null && messageModelCalls.containsKey(messageId)) {
                var enriched = new LinkedHashMap<String, Object>();
                data.forEach((key, value) -> enriched.put(String.valueOf(key), value));
                enriched.put("modelCallId", messageModelCalls.get(messageId));
                payload = enriched;
            }
        }
        if (stepId != null && payload instanceof Map<?, ?> data) {
            var scoped = new LinkedHashMap<String, Object>();
            data.forEach((key, value) -> scoped.put(String.valueOf(key), value));
            scoped.putIfAbsent("stepId", stepId);
            payload = scoped;
        }
        String json = JsonUtils.getJsonCodec().toJson(typedPayload(payload));
        int byteLength = json.getBytes(StandardCharsets.UTF_8).length;
        if (pendingBytes + byteLength > 16 * 1024 * 1024)
            throw new JournalException("Thread pending buffer exhausted");
        long seq = durableSeq + pending.size() + 1;
        var accepted =
                new JournalEvent(
                        JournalEvent.SCHEMA_VERSION,
                        UUID.randomUUID().toString(),
                        seq,
                        System.currentTimeMillis(),
                        type,
                        runId,
                        turnId,
                        required,
                        json);
        JournalEventTypes.validate(accepted);
        pending.add(accepted);
        pendingBytes += byteLength;
        acceptedVersion++;
        if (!bufferedStartup) scheduleFlush();
        return seq;
    }

    /** Give the host a separate presentation lane without assigning a durable sequence. */
    public void observation(String type, Map<String, Object> payload) {
        observation(type, payload, true);
    }

    private void observation(
            String type, Map<String, Object> payload, boolean recordWithoutLiveLane) {
        var data = new LinkedHashMap<>(payload);
        synchronized (this) {
            check();
            if (stepId != null) data.putIfAbsent("stepId", stepId);
            if ("model/chunk".equals(type) && data.get("chunk") instanceof ChatResponse chunk)
                messageModelCalls.put(chunk.getId(), String.valueOf(data.get("modelCallId")));
        }
        if (!log.observe(
                        writer,
                        new ThreadJournal.Observation(
                                UUID.randomUUID().toString(),
                                System.currentTimeMillis(),
                                type,
                                runId,
                                turnId,
                                data))
                && recordWithoutLiveLane) append(type, data);
    }

    // Map<String, Object> erases polymorphic block types in Jackson. Preserve their discriminator
    // before freezing native payloads, including action results and external tool requests.
    private static Object typedPayload(Object value) {
        if (value instanceof ContentBlock block)
            return JsonUtils.getJsonCodec()
                    .fromJson(JsonUtils.getJsonCodec().toJson(block), Map.class);
        if (value instanceof Map<?, ?> map) {
            var copy = new LinkedHashMap<Object, Object>();
            map.forEach((key, item) -> copy.put(key, typedPayload(item)));
            return copy;
        }
        if (value instanceof List<?> list)
            return list.stream().map(InvocationRecorder::typedPayload).toList();
        return value;
    }

    @Name("io.agentscope.JournalFlushQueue")
    @Enabled(false)
    @StackTrace(false)
    private static final class FlushQueueTiming extends Event {
        private static final EventType TYPE = EventType.getEventType(FlushQueueTiming.class);
        String turnId;

        static FlushQueueTiming start(String turnId) {
            if (turnId == null || !TYPE.isEnabled()) return null;
            var timing = new FlushQueueTiming();
            timing.turnId = turnId;
            timing.begin();
            return timing;
        }
    }

    public Mono<Void> flush() {
        return flush(false);
    }

    private Mono<Void> flush(boolean firstDirectModel) {
        return Mono.defer(
                () -> {
                    long target;
                    synchronized (this) {
                        check();
                        target = acceptedVersion;
                    }
                    return flushThrough(target, firstDirectModel);
                });
    }

    private Mono<Void> flushThrough(long target, boolean firstDirectModel) {
        Mono<Void> active;
        synchronized (this) {
            check();
            if (flushing == null) {
                var identity = new AtomicReference<Mono<Void>>();
                var timing = FlushQueueTiming.start(turnId);
                var flush =
                        Mono.<Void>fromRunnable(
                                () -> {
                                    if (timing != null) timing.commit();
                                    flushNow();
                                });
                var write =
                        Mono.defer(
                                () -> {
                                    // Check the thread of the first actual subscriber. Another
                                    // observer
                                    // may subscribe to the cached barrier before its creator does.
                                    boolean onStartupWorker;
                                    synchronized (this) {
                                        onStartupWorker =
                                                firstDirectModel
                                                        && bufferedStartup
                                                        && startupCommitWorker.getAsBoolean();
                                    }
                                    return JournalSchedulers.onCommitWorker()
                                                    || (onStartupWorker
                                                            && !Schedulers.isInNonBlockingThread())
                                            ? flush
                                            : flush.subscribeOn(JournalSchedulers.commits());
                                });
                var work =
                        write.doOnSuccess(ignored -> clearFlush(identity.get()))
                                .doOnError(
                                        error -> {
                                            failed(error);
                                            clearFlush(identity.get());
                                        })
                                // One cancelled observer must not cancel another observer's durable
                                // barrier.
                                .cache();
                identity.set(work);
                flushing = work;
            }
            active = flushing;
        }
        return active.then(
                Mono.defer(
                        () -> {
                            synchronized (this) {
                                // A later close/failure cannot revoke an acknowledged prefix.
                                if (flushedVersion >= target) return Mono.empty();
                                check();
                            }
                            return flushThrough(target, firstDirectModel);
                        }));
    }

    private synchronized void clearFlush(Mono<Void> identity) {
        if (flushing == identity) flushing = null;
    }

    /** Blocking boundary for synchronous state and tool integrations; remote IO never holds the recorder state monitor. */
    public void flushNow() {
        writerLock.lock();
        try {
            List<JournalEvent> batch;
            long expected;
            long target;
            String identity;
            boolean batchContainsStartupCheckpoint;
            String batchedStartupEventId;
            synchronized (this) {
                check();
                cancelDelayedFlush();
                batch = List.copyOf(pending);
                expected = durableSeq;
                target = acceptedVersion;
                if (!batch.isEmpty() && batchId == null) batchId = UUID.randomUUID().toString();
                identity = batchId;
                batchContainsStartupCheckpoint = false;
                batchedStartupEventId = null;
                if (startupCheckpointSeq > durableSeq
                        && startupCheckpointSeq <= durableSeq + batch.size()) {
                    int snapshotIndex = (int) (startupCheckpointSeq - durableSeq - 1);
                    var snapshotEvent = batch.get(snapshotIndex);
                    if (snapshotEvent.seq() == startupCheckpointSeq
                            && "state/checkpoint".equals(snapshotEvent.type())
                            && snapshotEvent.eventId().equals(startupCheckpointEventId)) {
                        batchContainsStartupCheckpoint = true;
                        batchedStartupEventId = startupCheckpointEventId;
                    }
                }
                // Once the snapshot is handed to commit, later captures must append a suffix
                // instead of mutating events that are already in flight.
                startupCheckpointSeq = -1;
            }
            log.renew(writer, LEASE);
            if (batch.isEmpty()) return;
            var head = log.commit(writer, identity, expected, batch);
            synchronized (this) {
                durableSeq = head.seq();
                flushedVersion = target;
                pending.subList(0, batch.size()).clear();
                // Hosted logs may discard diagnostic events. Rebase only the uncommitted suffix.
                pendingBytes = 0;
                for (int i = 0; i < pending.size(); i++) {
                    var event = pending.get(i);
                    long rebasedSeq = durableSeq + i + 1;
                    pending.set(i, withSeq(event, rebasedSeq));
                    if (startupCheckpointSeq >= 0
                            && event.eventId().equals(startupCheckpointEventId))
                        startupCheckpointSeq = rebasedSeq;
                    pendingBytes += event.payloadJson().getBytes(StandardCharsets.UTF_8).length;
                }
                batchId = null;
                if (batchContainsStartupCheckpoint
                        && bufferedStartup
                        && batchedStartupEventId.equals(startupCheckpointEventId)) {
                    bufferedStartup = false;
                    if (!pending.isEmpty()) scheduleFlush();
                }
            }
        } catch (RuntimeException error) {
            failed(error);
            throw new JournalException("Failed to commit session prefix", error);
        } finally {
            writerLock.unlock();
        }
        exportCommitted();
    }

    private void exportCommitted() {
        if (log.ownsExport()) {
            // The journal owns a shared, per-Thread coordinator: one serialized path and one cursor
            // across the invocation and settlement journal instances. The recorder must not keep a
            // second exporter, or the two paths would read-advance the same cursor concurrently.
            log.requestExport();
            return;
        }
        if (exporter == null) return;
        exportRequested.set(true);
        if (!exporting.compareAndSet(false, true)) return;
        try {
            JournalSchedulers.maintenance().schedule(this::drainExport);
        } catch (RuntimeException rejected) {
            // A rejected/closed scheduler must not latch exporting forever: every later commit
            // would then only set the demand and return, stalling projection permanently. Redrive
            // through the timer scheduler (independent of maintenance) so the demand is consumed
            // even if this was the last commit (e.g. close()).
            exporting.set(false);
            LOGGER.warn("Committed session export schedule rejected: {}", rejected.toString());
            if (exportRetryScheduled.compareAndSet(false, true)) {
                try {
                    JournalSchedulers.timer()
                            .schedule(
                                    () -> {
                                        exportRetryScheduled.set(false);
                                        exportCommitted();
                                    },
                                    1,
                                    TimeUnit.SECONDS);
                } catch (RuntimeException timerRejected) {
                    exportRetryScheduled.set(false);
                    LOGGER.warn(
                            "Committed session export redrive rejected: {}",
                            timerRejected.toString());
                }
            }
        }
    }

    private void drainExport() {
        long startNanos = System.nanoTime();
        boolean giveUp = false;
        try {
            // A commit that arrives while a drain is running must not be dropped: keep
            // draining until no request is left.
            drainLoop();
            // Push whatever the sink buffered (e.g. a parked turn's tail below the last
            // flush boundary). This is the asynchronous counterpart of the close path: the
            // backend report must never wait for projection export, so this runs here and
            // not under the recorder lock.
            exporter.flush();
            exportFailures.set(0);
            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
            if (elapsedMs > 5000) {
                // A slow drain here delays nothing on the completion path (it is async), but it
                // tells us the projection is the bottleneck when history lags the live stream.
                LOGGER.warn("Committed session export took {}ms", elapsedMs);
            }
        } catch (RuntimeException error) {
            // A parked (WAITING) turn produces no further commits, so without a redrive the
            // projection would lag until the next resume. Redrive with backoff; a concurrent
            // commit still redrives immediately through the finally block below.
            int failures = exportFailures.incrementAndGet();
            if (failures <= EXPORT_MAX_RETRIES && exportRetryScheduled.compareAndSet(false, true)) {
                long delaySecs = 1L << Math.min(failures, 5);
                LOGGER.warn(
                        "Committed session export failed (attempt {}), retrying in {}s: {}",
                        failures,
                        delaySecs,
                        error.toString());
                try {
                    JournalSchedulers.timer()
                            .schedule(
                                    () -> {
                                        exportRetryScheduled.set(false);
                                        exportRequested.set(true);
                                        exportCommitted();
                                    },
                                    delaySecs,
                                    TimeUnit.SECONDS);
                } catch (RuntimeException rejected) {
                    exportRetryScheduled.set(false);
                    LOGGER.warn("Committed session export retry rejected: {}", rejected.toString());
                }
            } else if (failures > EXPORT_MAX_RETRIES) {
                LOGGER.warn(
                        "Committed session export gave up after {} attempts;"
                                + " scheduling a slow redrive: {}",
                        failures,
                        error.toString());
                // drainLoop() consumed this round's demand. Keeping only the flag would strand
                // the tail when the turn is closed/parked and produces no further commit.
                exportFailures.set(0);
                exportRequested.set(true);
                giveUp = true;
                if (exportRetryScheduled.compareAndSet(false, true)) {
                    try {
                        JournalSchedulers.timer()
                                .schedule(
                                        () -> {
                                            exportRetryScheduled.set(false);
                                            exportRequested.set(true);
                                            exportCommitted();
                                        },
                                        60,
                                        TimeUnit.SECONDS);
                    } catch (RuntimeException rejected) {
                        exportRetryScheduled.set(false);
                        // No scheduler left to consume the demand (shutdown in progress).
                        exportRequested.set(false);
                        LOGGER.warn(
                                "Committed session export slow redrive rejected: {}",
                                rejected.toString());
                    }
                }
            }
        } finally {
            exporting.set(false);
            if (!giveUp && exportRequested.get()) exportCommitted();
        }
    }

    private void drainLoop() {
        while (exportRequested.compareAndSet(true, false)) exporter.drain();
    }

    /** Explicit acknowledged boundary for existing synchronous domain mutation code. */
    public void recordNow(String type, Object payload) {
        writerLock.lock();
        try {
            append(type, payload);
            flushNow();
        } finally {
            writerLock.unlock();
        }
    }

    /** Reads a durable domain fact, never an in-flight buffer. */
    public Optional<JournalEvent> findLast(String type, Predicate<JournalEvent> predicate) {
        long cursor = 0;
        JournalEvent found = null;
        for (var event : log.scan(log.recoveryPosition(), log.head().seq()))
            if (event.type().equals(type) && predicate.test(event)) found = event;
        return Optional.ofNullable(found);
    }

    public void actionStarted(String toolCallId, String actionId) {
        actionIds.put(toolCallId, actionId);
    }

    public String actionId(String toolCallId) {
        return actionIds.getOrDefault(toolCallId, "");
    }

    public Mono<Void> record(String type, Object payload) {
        return Mono.defer(
                () -> {
                    append(type, payload);
                    return flush();
                });
    }

    public synchronized void captureState(AgentState state, String reason) {
        check();
        String json = state.toJson();
        boolean checkpointStateUnchanged = json.equals(previousState);
        boolean emittedStateUnchanged =
                previousState == emittedState
                        ? checkpointStateUnchanged
                        : json.equals(emittedState);
        if (checkpointStateUnchanged
                && emittedStateUnchanged
                && executionPosition.equals(previousPosition)
                && Objects.equals(pendingModelCallId, previousPendingModelCallId)
                && Objects.equals(modelAnswerId, previousModelAnswerId)
                && state.getContext().stream()
                        .allMatch(message -> recordedMessages.contains(message.getId()))) return;
        var currentMessages = state.getContext();
        var messages =
                emittedStateUnchanged && currentMessages.size() == previousMessages.size()
                        ? previousMessages
                        : messageJson(state);
        int prefix = 0;
        while (prefix < previousMessages.size()
                && prefix < messages.size()
                && previousMessages.get(prefix).equals(messages.get(prefix))) prefix++;
        if (prefix < previousMessages.size())
            append(
                    "context/replaced",
                    Map.of(
                            "reason",
                            reason,
                            "messages",
                            currentMessages,
                            "previousAsOfSeq",
                            durableSeq));
        for (int i = 0; i < messages.size(); i++) {
            Msg message = currentMessages.get(i);
            if (!recordedMessages.add(message.getId())) continue;
            if (inputMessages.contains(message.getId()))
                append("input/applied", Map.of("inputId", message.getId()));
            String type =
                    message.hasContentBlocks(ToolResultBlock.class)
                            ? "tool/result"
                            : message.getRole() == MsgRole.ASSISTANT
                                    ? "message/assistant"
                                    : message.getRole() == MsgRole.SYSTEM
                                            ? "message/system"
                                            : "message/user";
            append(type, Map.of("message", message));
            for (ToolUseBlock use : message.getContentBlocks(ToolUseBlock.class))
                append(
                        "tool/requested",
                        Map.of(
                                "messageId",
                                message.getId(),
                                "toolCallId",
                                use.getId(),
                                "call",
                                use));
        }
        if (!emittedStateUnchanged) {
            var current = JsonUtils.getJsonCodec().fromJson(json, Map.class);
            var old =
                    emittedState == null
                            ? Map.of()
                            : JsonUtils.getJsonCodec().fromJson(emittedState, Map.class);
            for (String field :
                    List.of("tasks_context", "plan_mode_context", "permission_context")) {
                Object value = current.get(field);
                if (value != null && !Objects.equals(value, old.get(field)))
                    append(
                            field.equals("tasks_context")
                                    ? "task/changed"
                                    : field.equals("plan_mode_context")
                                            ? "plan/changed"
                                            : "permission/changed",
                            Map.of("state", value));
            }
        }
        boolean checkpointChanged =
                !checkpointStateUnchanged
                        || !executionPosition.equals(previousPosition)
                        || !Objects.equals(pendingModelCallId, previousPendingModelCallId)
                        || !Objects.equals(modelAnswerId, previousModelAnswerId);
        if (checkpointChanged) {
            if (!replacePendingStartupCheckpoint(json, reason)) {
                String checkpointId = UUID.randomUUID().toString();
                append(
                        "state/checkpoint",
                        checkpointData(json, reason, checkpointId, lastCheckpointId));
                lastCheckpointId = checkpointId;
            }
        }
        previousState = json;
        emittedState = json;
        previousPosition = executionPosition;
        previousPendingModelCallId = pendingModelCallId;
        previousModelAnswerId = modelAnswerId;
        previousMessages = messages;
    }

    private Map<String, Object> checkpointData(
            String json, String reason, String checkpointId, String parentCheckpointId) {
        var data =
                new LinkedHashMap<String, Object>(
                        Map.of(
                                "projectorVersion",
                                1,
                                "stateJson",
                                json,
                                "reason",
                                reason,
                                "executionPosition",
                                executionPosition));
        if (pendingModelCallId != null) data.put("pendingModelCallId", pendingModelCallId);
        if (modelAnswerId != null) data.put("modelAnswerId", modelAnswerId);
        // LangGraph-style chain: a checkpoint knows its predecessor, so a branch can be traced.
        data.put("checkpointId", checkpointId);
        if (parentCheckpointId != null) data.put("parentCheckpointId", parentCheckpointId);
        return data;
    }

    /** Native progress is committed with state, never inferred from Run/Step counts. */
    public synchronized AgentExecutionPosition executionPosition() {
        return executionPosition;
    }

    /** The host may provide a position before execution starts. */
    public synchronized void executionPosition(AgentExecutionPosition position) {
        if (stepId != null) throw new JournalException("Execution has already started");
        executionPosition = Objects.requireNonNull(position);
    }

    private static List<String> messageJson(AgentState state) {
        return state.getContext().stream().map(m -> JsonUtils.getJsonCodec().toJson(m)).toList();
    }

    private static String findLastCheckpointId(ThreadJournal log, long after, long through) {
        if (through <= after) return null;
        String id = null;
        for (var event : log.scanMetadata(after, through))
            if ("state/checkpoint".equals(event.type())
                    && event.data().get("checkpointId") instanceof String value) id = value;
        return id;
    }

    /** Acknowledged checkpoint for synchronous callers already inside this execution. */
    public void checkpointNow(AgentState state, String reason) {
        writerLock.lock();
        try {
            captureState(state, reason);
            flushNow();
        } finally {
            writerLock.unlock();
        }
    }

    /** Commits a recovery-critical fact with its state, even when state capture deduplicates. */
    public void checkpointedRecordNow(
            AgentState state, String reason, String type, Object payload) {
        writerLock.lock();
        try {
            synchronized (this) {
                captureState(state, reason);
                boolean checkpoint =
                        pending.stream().anyMatch(event -> "state/checkpoint".equals(event.type()));
                append(type, payload);
                if (!checkpoint) {
                    String checkpointId = UUID.randomUUID().toString();
                    append(
                            "state/checkpoint",
                            checkpointData(state.toJson(), reason, checkpointId, lastCheckpointId));
                    lastCheckpointId = checkpointId;
                }
            }
            flushNow();
        } finally {
            writerLock.unlock();
        }
    }

    public Mono<Void> checkpoint(AgentState state, String reason) {
        return Mono.defer(
                () -> {
                    synchronized (this) {
                        captureState(state, reason);
                    }
                    return flush();
                });
    }

    public Mono<Void> start(List<Msg> input, AgentState state) {
        return start(input, state, false);
    }

    public Mono<Void> start(List<Msg> input, AgentState state, boolean deferFlush) {
        return start(input, state, deferFlush, () -> false);
    }

    /** Allows the first model barrier to reuse an existing blocking preparation worker. */
    public Mono<Void> start(
            List<Msg> input,
            AgentState state,
            boolean deferFlush,
            BooleanSupplier startupCommitWorker) {
        Objects.requireNonNull(startupCommitWorker, "startupCommitWorker");
        return Mono.defer(
                () -> {
                    stageStart(input, state, deferFlush, startupCommitWorker);
                    return deferFlush ? Mono.empty() : flush();
                });
    }

    private synchronized void stageStart(
            List<Msg> input,
            AgentState state,
            boolean deferFlush,
            BooleanSupplier startupCommitWorker) {
        bufferedStartup = deferFlush;
        this.startupCommitWorker = startupCommitWorker;
        if (deferFlush) cancelDelayedFlush();
        boolean pendingBaseline =
                pending.stream()
                        .anyMatch(
                                event ->
                                        event.type().equals("migration/baseline")
                                                || event.type().equals("state/initialized"));
        String stateJson = state.toJson();
        if (initial.stateJson() == null && !pendingBaseline)
            append(
                    "state/initialized",
                    Map.of("stateJson", stateJson, "coverage", "baseline_only"));
        if (!initial.activeRuns().isEmpty())
            append(
                    "recovery/applied",
                    Map.of(
                            "interruptedRuns",
                            initial.activeRuns(),
                            "sourceSeq",
                            initial.asOfSeq()));
        append("run/start", Map.of("executionRunId", runId, "coverage", "adapter_chunks"));
        if (input != null) for (var message : input) inputMessages.add(message.getId());
        append("input/received", Map.of("messages", input == null ? List.of() : input));
        // A crash before the first model boundary must recover this invocation's
        // starting position, not counters from an earlier completed call.
        String checkpointId = UUID.randomUUID().toString();
        startupCheckpointId = checkpointId;
        startupCheckpointParentId = lastCheckpointId;
        startupCheckpointSeq =
                append(
                        "state/checkpoint",
                        checkpointData(
                                stateJson, "run_start", checkpointId, startupCheckpointParentId));
        startupCheckpointEventId = pending.get(pending.size() - 1).eventId();
        lastCheckpointId = checkpointId;
        previousState = stateJson;
        previousPosition = executionPosition;
        previousPendingModelCallId = pendingModelCallId;
        previousModelAnswerId = modelAnswerId;
    }

    /**
     * The startup checkpoint is still buffered with the first model barrier, so both become one
     * atomic commit. Relocating it to the end of the still-uncommitted batch (instead of rewriting
     * its payload in place) keeps the invariant that a checkpoint's seq reflects every fact its
     * state already contains, while still keeping only one full state payload per commit.
     */
    private boolean replacePendingStartupCheckpoint(String stateJson, String reason) {
        if (startupCheckpointSeq < 0) return false;
        int index = -1;
        for (int i = 0; i < pending.size(); i++) {
            var candidate = pending.get(i);
            if (candidate.eventId().equals(startupCheckpointEventId)
                    && candidate.seq() == startupCheckpointSeq
                    && "state/checkpoint".equals(candidate.type())) {
                index = i;
                break;
            }
        }
        if (index < 0) return false;
        var current = pending.get(index);
        Map<String, Object> payload =
                checkpointData(stateJson, reason, startupCheckpointId, startupCheckpointParentId);
        if (stepId != null) {
            var scoped = new LinkedHashMap<String, Object>();
            payload.forEach((key, value) -> scoped.put(key, value));
            scoped.putIfAbsent("stepId", stepId);
            payload = scoped;
        }
        String json = JsonUtils.getJsonCodec().toJson(typedPayload(payload));
        int byteLength = json.getBytes(StandardCharsets.UTF_8).length;
        int previousBytes = current.payloadJson().getBytes(StandardCharsets.UTF_8).length;
        if (pendingBytes - previousBytes + byteLength > 16 * 1024 * 1024)
            throw new JournalException("Thread pending buffer exhausted");
        JournalEventTypes.validate(
                new JournalEvent(
                        current.schemaVersion(),
                        current.eventId(),
                        current.seq(),
                        current.occurredAt(),
                        current.type(),
                        current.executionRunId(),
                        current.turnId(),
                        current.required(),
                        json));
        pending.remove(index);
        pendingBytes -= previousBytes;
        for (int i = index; i < pending.size(); i++)
            pending.set(i, withSeq(pending.get(i), durableSeq + i + 1));
        long relocatedSeq = durableSeq + pending.size() + 1;
        pending.add(
                new JournalEvent(
                        current.schemaVersion(),
                        current.eventId(),
                        relocatedSeq,
                        System.currentTimeMillis(),
                        current.type(),
                        current.executionRunId(),
                        current.turnId(),
                        current.required(),
                        json));
        pendingBytes += byteLength;
        startupCheckpointSeq = relocatedSeq;
        return true;
    }

    private static JournalEvent withSeq(JournalEvent event, long seq) {
        if (event.seq() == seq) return event;
        return new JournalEvent(
                event.schemaVersion(),
                event.eventId(),
                seq,
                event.occurredAt(),
                event.type(),
                event.executionRunId(),
                event.turnId(),
                event.required(),
                event.payloadJson());
    }

    private synchronized boolean bufferedStartup() {
        return bufferedStartup;
    }

    /** Force the staged start before an effect backed by a different durable write. */
    public void flushStartupNow() {
        if (bufferedStartup()) flushNow();
    }

    public synchronized void step(int iteration) {
        executionPosition = new AgentExecutionPosition(iteration, Math.max(0, iteration - 1));
        startStep(iteration, "REASONING", stepId == null ? interruptedStep : null);
    }

    /** A logical decision has entered native state; transport retries do not call this again. */
    public synchronized void reasoningCompleted(int iteration) {
        reasoningCompleted(iteration, null);
    }

    /** Preserve a terminal model answer until this Run finishes. */
    public synchronized void reasoningCompleted(int iteration, Msg answer) {
        executionPosition = new AgentExecutionPosition(Math.addExact(iteration, 1), iteration);
        if (answer != null) modelAnswerId = answer.getId();
        pendingModelCallId = null;
    }

    public synchronized String pendingModelCallId() {
        return pendingModelCallId;
    }

    /** Check ownership of a suspended model call before recording the next Run or its inputs. */
    public void verifyModelContinuation(boolean hasHost, List<Msg> input) {
        if (pendingModelCallId == null && modelAnswerId == null) return;
        if (!hasHost
                || turnId == null
                || !turnId.equals(modelContinuationTurnId)
                || input != null && !input.isEmpty())
            throw new JournalException(
                    "Thread requires a model continuation on Turn " + modelContinuationTurnId);
    }

    public Msg modelAnswer(AgentState state) {
        if (modelAnswerId == null) return null;
        return state.getContext().stream()
                .filter(message -> modelAnswerId.equals(message.getId()))
                .findFirst()
                .orElseThrow(() -> new JournalException("Missing model answer " + modelAnswerId));
    }

    /** A new Step in this Run continues the prior acting phase without another model decision. */
    public synchronized void resumeStep(int iteration) {
        executionPosition = new AgentExecutionPosition(Math.addExact(iteration, 1), iteration);
        startStep(iteration, "ACTING", interruptedStep);
    }

    /** Finalization continues the current Step, or starts a new continuation after recovery. */
    public synchronized void finalizationStep() {
        if (stepId == null) {
            startStep(executionPosition.reasoningIteration(), "FINALIZATION", interruptedStep);
        } else if (!"FINALIZATION".equals(stepPhase)) {
            stepPhase = "FINALIZATION";
            append("step/phase", stepData(null));
        }
    }

    private void startStep(int iteration, String phase, String source) {
        if (stepId != null) append("step/end", stepData("continued"));
        stepId = UUID.randomUUID().toString();
        stepPhase = phase;
        stepSource = source;
        var data = stepData(null);
        data.put("iteration", iteration);
        append("step/start", data);
    }

    public synchronized void actingStep() {
        if (stepId == null || "ACTING".equals(stepPhase)) return;
        stepPhase = "ACTING";
        append("step/phase", stepData(null));
    }

    private Map<String, Object> stepData(String status) {
        var data = new LinkedHashMap<String, Object>();
        data.put("stepId", stepId);
        data.put("phase", stepPhase);
        data.put("resumedFromStepId", stepSource);
        if (status != null) data.put("status", status);
        return data;
    }

    public synchronized void result(Msg result) {
        if (result != null) resultJson = JsonUtils.getJsonCodec().toJson(result);
        resultOutcome = RunOutcome.fromResult(result);
    }

    public Mono<Void> finish(AgentState state, String status) {
        return Mono.defer(() -> bufferedStartup() ? flush() : Mono.<Void>empty())
                .then(
                        Mono.defer(
                                () -> {
                                    synchronized (this) {
                                        RunOutcome invocation =
                                                "completed".equals(status) && resultOutcome != null
                                                        ? resultOutcome
                                                        : new RunOutcome(
                                                                RunOutcome.Status.fromValue(status),
                                                                null);
                                        if (invocation.status() == RunOutcome.Status.COMPLETED) {
                                            pendingModelCallId = null;
                                            modelAnswerId = null;
                                        }
                                        captureState(state, "run_" + status);
                                        String terminal = invocation.status().value();
                                        if (resultJson != null && !terminal.equals("suspended"))
                                            append(
                                                    "run/output",
                                                    Map.of(
                                                            "message",
                                                            JsonUtils.getJsonCodec()
                                                                    .fromJson(
                                                                            resultJson, Map.class),
                                                            "status",
                                                            terminal.equals("completed")
                                                                    ? "completed"
                                                                    : "incomplete"));
                                        Map<String, Object> outcome = new LinkedHashMap<>();
                                        outcome.put("status", terminal);
                                        outcome.put("reason", invocation.reason());
                                        if (stepId != null) {
                                            append("step/end", stepData(terminal));
                                            stepId = null;
                                        }
                                        append("run/end", outcome);
                                    }
                                    return flush();
                                }))
                .then(Mono.<Void>fromRunnable(this::close).subscribeOn(JournalSchedulers.commits()))
                .onErrorResume(
                        error ->
                                Mono.<Void>fromRunnable(this::close)
                                        .subscribeOn(JournalSchedulers.commits())
                                        .then(Mono.error(error)));
    }

    public void close() {
        writerLock.lock();
        try {
            synchronized (this) {
                if (closed) return;
                closed = true;
                heartbeat.dispose();
                cancelDelayedFlush();
            }
            // Hand the tail to the async drain instead of pushing it synchronously: the backend
            // completion report must not wait for projection export.
            exportCommitted();
            try {
                log.release(writer);
            } catch (RuntimeException error) {
                synchronized (this) {
                    if (failure == null) throw error;
                }
            }
        } finally {
            writerLock.unlock();
        }
    }

    /** Capture only runtime facts that are not already captured at the model/tool boundary. */
    public void observe(AgentEvent event) {
        // A forwarded child's requests belong to its own journal, never the parent's inbox.
        if (event.getExecution() != null && !runId.equals(event.getExecution().runId())) return;
        if (event.getSource() != null && !event.getSource().isBlank()) return;
        if (event instanceof ThinkingBlockDeltaEvent delta) {
            if (delta.getDelta() != null && !delta.getDelta().isEmpty())
                observation(
                        "presentation/thinking",
                        Map.of(
                                "replyId", delta.getReplyId(),
                                "blockId", delta.getBlockId(),
                                "text", delta.getDelta()),
                        false);
            return;
        }
        if (event instanceof TextBlockDeltaEvent delta) {
            if (delta.getDelta() != null && !delta.getDelta().isEmpty())
                observation(
                        "presentation/text",
                        Map.of(
                                "replyId", delta.getReplyId(),
                                "blockId", delta.getBlockId(),
                                "text", delta.getDelta()));
            return;
        }
        if (event instanceof ToolCallDeltaEvent delta) {
            if (delta.getDelta() != null && !delta.getDelta().isEmpty()) {
                var data = new LinkedHashMap<String, Object>();
                data.put("replyId", delta.getReplyId());
                data.put("toolCallId", delta.getToolCallId());
                if (delta.getToolCallName() != null) data.put("name", delta.getToolCallName());
                data.put("text", delta.getDelta());
                observation("presentation/tool_arguments", data);
            }
            return;
        }
        if (event instanceof ToolResultEndEvent result) {
            append(
                    "presentation/tool_result",
                    Map.of(
                            "toolCallId",
                            result.getToolCallId(),
                            "status",
                            result.getState().name()));
            return;
        }
        if (event instanceof RequireUserConfirmEvent confirmation) {
            for (var call : confirmation.getToolCalls())
                append(
                        "interaction/requested",
                        Map.of("requestId", call.getId(), "kind", "confirmation", "call", call));
            return;
        }
        if (event instanceof RequireExternalExecutionEvent external) {
            // A delayed flush must not publish a partial model action to the execution host.
            synchronized (this) {
                int start = pending.size();
                int bytes = pendingBytes;
                long version = acceptedVersion;
                try {
                    for (var call : external.getToolCalls())
                        append(
                                "interaction/requested",
                                Map.of(
                                        "requestId",
                                        call.getId(),
                                        "kind",
                                        "external_execution",
                                        "call",
                                        call));
                } catch (RuntimeException invalid) {
                    pending.subList(start, pending.size()).clear();
                    pendingBytes = bytes;
                    acceptedVersion = version;
                    throw invalid;
                }
            }
            return;
        }
        if (event instanceof ExternalExecutionResultEvent external) {
            for (var result : external.getToolResults())
                append(
                        "interaction/resolved",
                        Map.of(
                                "requestId",
                                result.getId(),
                                "kind",
                                "external_execution",
                                "result",
                                result));
            return;
        }
        if (event instanceof UserConfirmResultEvent confirmed) {
            for (var result : confirmed.getConfirmResults())
                append(
                        "interaction/resolved",
                        Map.of(
                                "requestId",
                                result.getToolCall().getId(),
                                "kind",
                                "confirmation",
                                "result",
                                result));
            return;
        }

        String type =
                switch (event.getType().name()) {
                    case "REQUEST_STOP" -> "run/stop_requested";
                    case "REQUIRE_USER_CONFIRM", "REQUIRE_EXTERNAL_EXECUTION" ->
                            "interaction/requested";
                    case "USER_CONFIRM_RESULT", "EXTERNAL_EXECUTION_RESULT" ->
                            "interaction/resolved";
                    case "HINT_BLOCK" -> "presentation/hint";
                    case "SUBAGENT_EXPOSED" -> "presentation/hint";
                    default -> null;
                };
        if (event instanceof CustomEvent custom) {
            type =
                    switch (custom.getName()) {
                        case "context_build" -> "context/build";
                        case "task_verification" -> "verification/result";
                        case "action_observation" -> null;
                        default -> "extension/" + custom.getName();
                    };
        }
        if (type != null) append(type, Map.of("event", event), !type.startsWith("extension/"));
    }

    public Mono<Void> prepareModel(
            ModelCallInput input, String callId, String purpose, AgentState state) {
        return prepareModel(input, callId, purpose, state, ModelPreparation.DIRECT, null);
    }

    Mono<Void> prepareModelAttempt(
            ModelCallInput input,
            String callId,
            String purpose,
            AgentState state,
            Map<String, Object> attempt) {
        return prepareModel(input, callId, purpose, state, ModelPreparation.DIRECT, attempt);
    }

    Mono<Void> prepareModelHandoff(
            ModelCallInput input, String callId, String purpose, AgentState state) {
        return prepareModel(input, callId, purpose, state, ModelPreparation.HANDOFF, null);
    }

    Mono<Void> collectModelReply(
            ModelCallInput input, String callId, String purpose, AgentState state) {
        return prepareModel(input, callId, purpose, state, ModelPreparation.COLLECT, null);
    }

    private enum ModelPreparation {
        DIRECT,
        HANDOFF,
        COLLECT
    }

    private Mono<Void> prepareModel(
            ModelCallInput input,
            String callId,
            String purpose,
            AgentState state,
            ModelPreparation preparation,
            Map<String, Object> attempt) {
        return Mono.defer(
                () -> {
                    synchronized (this) {
                        if (preparation == ModelPreparation.HANDOFF) pendingModelCallId = callId;
                        captureState(state, "before_model");
                        var payload = new LinkedHashMap<String, Object>();
                        payload.put("modelCallId", callId);
                        if (preparation == ModelPreparation.COLLECT)
                            payload.put("collecting", true);
                        payload.put("purpose", purpose);
                        payload.put("iteration", executionPosition.reasoningIteration());
                        payload.put("model", input.model().getModelName());
                        payload.put("messages", input.messages());
                        payload.put("tools", input.tools());
                        payload.put("options", log.journalOptions(input.options()));
                        append("request/prepared", payload);
                        append(
                                "model/dispatch",
                                Map.of("modelCallId", callId, "attemptId", callId));
                        if (attempt != null) append("model/request_started", attempt);
                    }
                    return flush(preparation == ModelPreparation.DIRECT);
                });
    }
}
