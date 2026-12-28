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
import io.agentscope.durable.DurableTypes.Commit;
import io.agentscope.durable.DurableTypes.CommitReceipt;
import io.agentscope.durable.DurableTypes.Frame;
import io.agentscope.durable.DurableTypes.Lease;
import io.agentscope.durable.DurableTypes.LeaseControl;
import io.agentscope.durable.DurableTypes.LiveEvent;
import io.agentscope.durable.DurableTypes.LiveEventInput;
import io.agentscope.durable.DurableTypes.RunView;
import io.agentscope.durable.DurableTypes.Signal;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.TurnInputs;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Invocation-scoped fenced access, never stored in a reusable Agent field. */
public final class HarnessContext {
    private final SessionBackend backend;
    private final Lease lease;
    private final DurableSettings settings;
    private final AtomicBoolean stopped;
    private final LiveEvents liveEvents;
    private final BooleanSupplier draining;
    // These invocation transitions can wait for a JDBC connection or network I/O.
    private final ReentrantLock invocationLock = new ReentrantLock();
    private Frame initialFrame;
    private final AtomicLong revision = new AtomicLong(-1);
    private final Supplier<LeaseControl> controls;
    private final String invocationRequest = UUID.randomUUID().toString();
    private RunView invocation;
    private volatile boolean ownershipReleased;
    private final Consumer<Runnable> localAbortSink;
    private final boolean nativeReconciliation;

    public HarnessContext(SessionBackend backend, Lease lease, AtomicBoolean stopped) {
        this(backend, lease, stopped, LiveEvents.none());
    }

    HarnessContext(
            SessionBackend backend, Lease lease, AtomicBoolean stopped, LiveEvents liveEvents) {
        this(backend, lease, stopped, liveEvents, () -> false);
    }

    HarnessContext(
            SessionBackend backend,
            Lease lease,
            AtomicBoolean stopped,
            LiveEvents liveEvents,
            BooleanSupplier draining) {
        this(
                backend,
                lease,
                stopped,
                liveEvents,
                draining,
                null,
                () -> backend.leaseControl(lease),
                DurableSettings.builder().build(),
                abort -> {});
    }

    HarnessContext(
            SessionBackend backend,
            Lease lease,
            AtomicBoolean stopped,
            LiveEvents liveEvents,
            BooleanSupplier draining,
            Frame initialFrame,
            Supplier<LeaseControl> controls,
            DurableSettings settings) {
        this(
                backend,
                lease,
                stopped,
                liveEvents,
                draining,
                initialFrame,
                controls,
                settings,
                abort -> {});
    }

    HarnessContext(
            SessionBackend backend,
            Lease lease,
            AtomicBoolean stopped,
            LiveEvents liveEvents,
            BooleanSupplier draining,
            Frame initialFrame,
            Supplier<LeaseControl> controls,
            DurableSettings settings,
            Consumer<Runnable> localAbortSink) {
        this(
                backend,
                lease,
                stopped,
                liveEvents,
                draining,
                initialFrame,
                controls,
                settings,
                localAbortSink,
                true);
    }

    HarnessContext(
            SessionBackend backend,
            Lease lease,
            AtomicBoolean stopped,
            LiveEvents liveEvents,
            BooleanSupplier draining,
            Frame initialFrame,
            Supplier<LeaseControl> controls,
            DurableSettings settings,
            Consumer<Runnable> localAbortSink,
            boolean nativeReconciliation) {
        this.settings = Objects.requireNonNull(settings);
        this.backend = Objects.requireNonNull(backend);
        this.lease = Objects.requireNonNull(lease);
        this.stopped = Objects.requireNonNull(stopped);
        this.liveEvents = Objects.requireNonNull(liveEvents);
        this.draining = Objects.requireNonNull(draining);
        this.initialFrame = initialFrame;
        if (initialFrame != null) revision.set(initialFrame.turn().revision());
        this.controls = Objects.requireNonNull(controls);
        this.localAbortSink = Objects.requireNonNull(localAbortSink);
        this.nativeReconciliation = nativeReconciliation;
    }

    /** Register the adapter's local stop hook; the runtime runs it before fencing the attempt. */
    public void registerLocalAbort(Runnable abort) {
        localAbortSink.accept(abort);
    }

    /**
     * Whether the deployment has a host-side provider that submits native tool reconciliation
     * evidence. Without one, parked UNKNOWN outcomes can never be resolved by the host.
     */
    public boolean nativeReconciliation() {
        return nativeReconciliation;
    }

    /** Whether this Turn has been cancelled; adapters poll this to stop native execution. */
    public boolean cancelled() {
        // The runtime sets stopped before fencing, which is faster and more reliable than a
        // backend round-trip.
        if (stopped.get()) return true;
        try {
            return backend.turn(lease.thread(), lease.turnId()).cancellationRequested();
        } catch (RuntimeException error) {
            return true;
        }
    }

    public DurableSettings settings() {
        return settings;
    }

    /** Check committed consumption across all Runs before starting a new logical model call. */
    public void checkModelBudget() {
        if (!settings.hasModelLimits()) return;
        check();
        var usage =
                backend.usage(
                        lease.session(), lease.thread().threadId(), lease.turnId(), null, false);
        var remaining = settings.remaining(usage);
        if (remaining.exhausted()) {
            String limit =
                    Long.valueOf(0).equals(remaining.modelCalls())
                            ? "maxModelCallsPerTurn"
                            : "maxTokensPerTurn";
            throw new DurableException(
                    DurableException.Code.INVALID, "Turn model quota reached: " + limit);
        }
    }

    public Lease lease() {
        return lease;
    }

    /** The backend this attempt writes through; local export sinks register against it. */
    public SessionBackend backend() {
        return backend;
    }

    /** The host is yielding ownership. Finish a durable phase and return without pausing the Turn. */
    public boolean draining() {
        return draining.getAsBoolean();
    }

    /** Identity fixed by this claim, materialized by the native start commit. */
    public String plannedRunId() {
        return plannedRunId(lease.thread(), lease.turnId(), lease.epoch());
    }

    static String plannedRunId(ThreadKey thread, String turnId, long epoch) {
        var claim = DurableJson.hash(List.of(thread, turnId, epoch));
        return "run_" + UUID.nameUUIDFromBytes(claim.getBytes(StandardCharsets.UTF_8));
    }

    /** Prepare immediately before one native call; retries keep the invocation's start identity. */
    public RunView prepareRun() {
        invocationLock.lock();
        try {
            check();
            if (invocation != null) return invocation;
            try {
                invocation = backend.prepareRun(lease, invocationRequest);
            } catch (DurableException uncertain) {
                if (uncertain.code() != DurableException.Code.UNAVAILABLE) throw uncertain;
                try {
                    invocation = backend.prepareRun(lease, invocationRequest);
                } catch (RuntimeException unresolved) {
                    stopped.set(true);
                    throw unresolved;
                }
            }
            return invocation;
        } finally {
            invocationLock.unlock();
        }
    }

    /** Discard stale host evidence without marking it as applied. */
    public void rejectNativeToolReconciliation(Signal signal) {
        check();
        backend.rejectNativeToolReconciliation(lease, signal.id());
    }

    /** Optional change hints; callers must still repair lost hints by reading durable state. */
    public Wakeups wakeups() {
        check();
        return backend.wakeups();
    }

    public Frame frame() {
        check();
        var frame = verify(backend.frame(lease));
        revision.accumulateAndGet(frame.turn().revision(), Math::max);
        return frame;
    }

    /** Forget committed Steps' text/thinking previews; tool output previews stay. */
    public void clearLiveMessages() {
        check();
        liveEvents.clearMessages(lease.thread().session(), lease.thread().threadId());
    }

    /** The committed starting state of this attempt, captured after ownership was proven. */
    public Frame initialFrame() {
        invocationLock.lock();
        try {
            check();
            if (initialFrame == null) initialFrame = frame();
            return verify(initialFrame);
        } finally {
            invocationLock.unlock();
        }
    }

    /** Last acknowledged Turn version for an optimistic write in this invocation. */
    public long commitRevision() {
        long observed = revision.get();
        return observed >= 0 ? observed : initialFrame().turn().revision();
    }

    /** Current invocation controls without loading native state. */
    public LeaseControl control() {
        check();
        return controls.get();
    }

    /** Read authoritative controls before crossing a provider boundary. */
    public LeaseControl verifyControl() {
        check();
        var control = backend.leaseControl(lease);
        revision.accumulateAndGet(control.revision(), Math::max);
        return control;
    }

    public TurnInputs pendingInputs() {
        check();
        var inputs = backend.pendingInputs(lease);
        revision.accumulateAndGet(inputs.control().revision(), Math::max);
        return inputs;
    }

    public long now() {
        return control().now();
    }

    private static Frame verify(Frame frame) {
        if (!frame.checkpoint().isNull()) {
            if (frame.checkpointMetadata() == null)
                throw new DurableException(
                        DurableException.Code.INCOMPATIBLE,
                        "Native checkpoint metadata is missing");
            frame.checkpointMetadata().verify(frame.definition(), frame.checkpoint());
        } else if (frame.checkpointMetadata() != null) {
            throw new DurableException(
                    DurableException.Code.INVALID, "Native checkpoint is missing");
        }
        return frame;
    }

    public List<JsonNode> journal(long after, int limit) {
        check();
        return backend.journal(lease, after, limit);
    }

    /** Reads committed history without requiring the current invocation's lease ownership. */
    public List<JsonNode> committedJournal(String branch, long after, int limit) {
        return backend.committedJournal(lease.thread(), branch, after, limit);
    }

    /** Read just the immutable journal suffix captured by the claim. */
    public List<JsonNode> replayJournal(long after, int limit) {
        return backend.replayJournal(lease, initialFrame().journalHead(), after, limit);
    }

    public CommitReceipt commit(Commit command) {
        invocationLock.lock();
        try {
            check();
            try {
                return observe(backend.commit(lease, command));
            } catch (DurableException uncertain) {
                if (uncertain.code() != DurableException.Code.UNAVAILABLE) throw uncertain;
                try {
                    // Replaying the same commit returns its receipt or performs the original write.
                    return observe(backend.commit(lease, command));
                } catch (RuntimeException unresolved) {
                    // Recovery must establish the committed state before any further native effect.
                    stopped.set(true);
                    throw unresolved;
                }
            }
        } finally {
            invocationLock.unlock();
        }
    }

    boolean ownershipReleased() {
        return ownershipReleased;
    }

    private CommitReceipt observe(CommitReceipt receipt) {
        revision.accumulateAndGet(receipt.revision(), Math::max);
        if (receipt.ownershipReleased()) ownershipReleased = true;
        return receipt;
    }

    /**
     * Publish presentation signals only after the native commit that produced them succeeded.
     * Delivery is best effort and can never change an acknowledged durable outcome.
     */
    public void publish(List<LiveEventInput> events) {
        for (var input : List.copyOf(events)) {
            try {
                liveEvents.publish(
                        new LiveEvent(
                                "1",
                                input.eventId(),
                                lease.session(),
                                lease.thread().threadId(),
                                lease.turnId(),
                                input.runId(),
                                input.stepId(),
                                input.occurredAt(),
                                input.type(),
                                input.data()));
            } catch (RuntimeException error) {
                System.getLogger(HarnessContext.class.getName())
                        .log(
                                System.Logger.Level.WARNING,
                                "Live event delivery failed; durable execution continues",
                                error);
            }
        }
    }

    public <T> ThreadState.Value<T> state(ThreadState<T> definition) {
        check();
        return definition.read(backend.threadState(lease.thread(), definition.name()));
    }

    public JsonNode resource(SessionResources.Request request) {
        check();
        try {
            return backend.resource(lease, request);
        } catch (DurableException uncertain) {
            if (uncertain.code() != DurableException.Code.UNAVAILABLE) throw uncertain;
            try {
                return backend.resource(lease, request);
            } catch (RuntimeException unresolved) {
                stopped.set(true);
                throw unresolved;
            }
        }
    }

    public SessionResources.Snapshot resourceSnapshot(SessionResources.Version version) {
        check();
        return backend.resourceSnapshot(lease, version);
    }

    /** Stop this native attempt; the runtime releases ownership and recovery reads committed state. */
    public void stop() {
        stopped.set(true);
    }

    public void check() {
        if (stopped.get() || Thread.currentThread().isInterrupted())
            throw new DurableException(DurableException.Code.FENCED, "Invocation stopped");
    }
}
