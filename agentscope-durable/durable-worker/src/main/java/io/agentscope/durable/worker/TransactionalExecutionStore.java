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

package io.agentscope.durable.worker;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableProtocol;
import io.agentscope.durable.DurableTypes.ExecutionReconciliation;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.OutputPage;
import io.agentscope.durable.ExecutionMessages;
import io.agentscope.durable.ExecutionMessages.Command;
import io.agentscope.durable.ExecutionMessages.Event;
import io.agentscope.durable.ExecutionMessages.Kind;
import io.agentscope.durable.store.RecordStore;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/** Transactional Hands ledger and immutable, replayable source event outbox. */
public final class TransactionalExecutionStore implements ExecutionStore {
    private final RecordStore records;
    private final String prefix;
    private final Consumer<String> publications;

    public record Received(String key, boolean runnable, boolean recovery) {}

    private record Mutation<T>(T result, boolean pendingEvents) {}

    public static final int DEFAULT_UNKNOWN_LIMIT = 8;
    private final int unknownLimit;

    public TransactionalExecutionStore(RecordStore records) {
        this(records, null, DEFAULT_UNKNOWN_LIMIT, key -> {});
    }

    public TransactionalExecutionStore(RecordStore records, String pool) {
        this(records, DurableJson.text(pool, "pool"), DEFAULT_UNKNOWN_LIMIT, key -> {});
    }

    public TransactionalExecutionStore(RecordStore records, String pool, int unknownLimit) {
        this(records, pool, unknownLimit, key -> {});
    }

    public TransactionalExecutionStore(
            RecordStore records, String pool, Consumer<String> publications) {
        this(records, DurableJson.text(pool, "pool"), DEFAULT_UNKNOWN_LIMIT, publications);
    }

    /** Freeze the maximum consecutive uncertain provider observations when admitting an execution. */
    public TransactionalExecutionStore(
            RecordStore records, String pool, int unknownLimit, Consumer<String> publications) {
        if (unknownLimit < 1) throw new IllegalArgumentException("unknownLimit must be positive");
        this.unknownLimit = unknownLimit;
        this.records = records;
        prefix =
                pool == null
                        ? "execution:"
                        : "execution-pool:"
                                + DurableJson.hash(DurableJson.text(pool, "pool"))
                                + ":";
        this.publications = Objects.requireNonNull(publications);
    }

    private static final int FORMAT = 3;

    public static final class State {
        public int format = FORMAT;
        public ExecutionRequest request;
        public String digest;
        public String owner;
        public long epoch;
        public long expiresAt;
        public long nextAttemptAt;
        public long createdAt;
        public long publicationPendingAt;
        public int consecutiveFailures;
        public int unknownLimit = DEFAULT_UNKNOWN_LIMIT;
        public int unknownObservations;
        public boolean outputEnabled;
        public boolean attempted;
        public boolean cancelled;
        public long sequence;
        public long publishedSequence;
        public long outputOffset;
        public boolean outputSealed = true;
        public boolean outputConfigured;
        public ExecutionResult result =
                new ExecutionResult(ExecutionState.PENDING, null, null, null);
        @JsonIgnore public RecordStore.Transaction tx;
    }

    private String key(ExecutionRequest request) {
        return prefix + ExecutionMessages.identity(request);
    }

    private static State read(RecordStore.Transaction tx) {
        var value = tx.get("");
        if (value == null || value.isNull()) return null;
        var format = value.path("format");
        if (!format.isIntegralNumber() || !format.canConvertToInt() || format.intValue() != FORMAT)
            throw failure(DurableException.Code.INCOMPATIBLE, "Unknown execution format");

        var state = DurableJson.convert(value, State.class);
        state.tx = tx;
        return state;
    }

    private static ExecutionResult publicResult(State state) {
        return new ExecutionResult(
                state.result.state().terminal() && !state.outputSealed
                        ? ExecutionState.RUNNING
                        : state.result.state(),
                state.request.executionId(),
                state.outputSealed ? state.result.result() : null,
                state.result.error());
    }

    private record WorkTimes(long publication, long start, long recovery, long available) {}

    private static WorkTimes workTimes(State state) {
        if (state == null) return new WorkTimes(-1, -1, -1, -1);
        boolean settled =
                state.result.state().terminal() && state.outputSealed
                        || state.unknownObservations >= state.unknownLimit;
        boolean recovery = state.attempted || state.cancelled;
        long readyAt = settled ? -1 : Math.max(state.expiresAt, state.nextAttemptAt);
        return new WorkTimes(
                state.publishedSequence < state.sequence ? 0 : -1,
                recovery ? -1 : readyAt,
                recovery ? readyAt : -1,
                readyAt);
    }

    private void save(State state, WorkTimes previous) {
        state.tx.put("", DurableJson.value(state));
        var current = workTimes(state);
        schedule(state, "hands-events:", previous.publication(), current.publication(), null);
        schedule(state, "hands-start:", previous.start(), current.start(), null);
        schedule(state, "hands-recovery:", previous.recovery(), current.recovery(), null);
        schedule(
                state,
                "hands:",
                previous.available(),
                current.available(),
                state.request.call().executor());
    }

    private void schedule(State state, String queue, long previous, long current, String route) {
        if (previous != current)
            state.tx.schedule(
                    queue + prefix, state.request.executionId(), current, DurableJson.value(route));
    }

    private <T> T transact(String key, BiFunction<State, Long, T> change) {
        Mutation<T> committed =
                records.transaction(
                        key,
                        tx -> {
                            var state = read(tx);
                            if (state == null)
                                throw failure(
                                        DurableException.Code.NOT_FOUND, "Execution not found");
                            long sequence = state.sequence;
                            var schedule = workTimes(state);
                            var value = change.apply(state, tx.now());
                            save(state, schedule);
                            return new Mutation<>(value, state.sequence > sequence);
                        });
        if (committed.pendingEvents()) publicationHint(key);
        return committed.result();
    }

    private void publicationHint(String key) {
        try {
            publications.accept(key);
        } catch (RuntimeException error) {
            System.getLogger(TransactionalExecutionStore.class.getName())
                    .log(
                            System.Logger.Level.WARNING,
                            "Execution outbox notification failed",
                            error);
        }
    }

    private static void same(State state, ExecutionRequest request) {
        if (!state.digest.equals(DurableJson.hash(request)))
            throw failure(DurableException.Code.CONFLICT, "Execution identity content changed");
    }

    private State create(RecordStore.Transaction tx, ExecutionRequest request) {
        var state = new State();
        state.tx = tx;
        state.createdAt = tx.now();
        state.unknownLimit = unknownLimit;
        state.request = request;
        state.digest = DurableJson.hash(request);
        emit(state, publicResult(state), null);
        return state;
    }

    private static String eventKey(long sequence) {
        return "event:" + String.format("%020d", sequence);
    }

    private static void emit(State state, ExecutionResult result, OutputPage output) {
        if (state.publishedSequence == state.sequence) state.publicationPendingAt = state.tx.now();
        if (output != null) state.tx.put("output:" + output.offset(), DurableJson.value(output));
        var event = ExecutionMessages.event(state.request, ++state.sequence, result, output);
        state.tx.put(eventKey(event.sequence()), DurableJson.value(event));
    }

    public ExecutionResult admit(ExecutionRequest request) {
        return records.transaction(
                key(request),
                tx -> {
                    var state = read(tx);
                    if (state == null) {
                        state = create(tx, request);
                        save(state, workTimes(null));
                    } else same(state, request);
                    return publicResult(state);
                });
    }

    public ExecutionResult query(ExecutionRequest request) {
        return records.snapshot(
                key(request),
                tx -> {
                    var state = read(tx);
                    if (state == null) return ExecutionResult.missing();
                    same(state, request);
                    return publicResult(state);
                });
    }

    public ExecutionResult cancel(ExecutionRequest request) {
        receive(ExecutionMessages.command(Kind.CANCEL, request));
        return query(request);
    }

    private static void cancel(State state) {
        if (state.cancelled) return;
        state.cancelled = true;
        state.nextAttemptAt = 0;
        state.unknownObservations = 0;
        if (!state.attempted && !state.result.state().terminal()) {
            state.result = new ExecutionResult(ExecutionState.CANCELLED, null, null, null);
            state.outputSealed = true;
            emit(state, publicResult(state), null);
        }
    }

    /** QUERY repairs missing source events; it never creates execution work. */
    public Received receive(Command command) {
        ExecutionMessages.validate(command);
        String key = key(command.request());
        var committed =
                records.transaction(
                        key,
                        tx -> {
                            var state = read(tx);
                            var schedule = workTimes(state);
                            if (state == null) {
                                if (command.kind() == Kind.QUERY)
                                    throw failure(
                                            DurableException.Code.NOT_FOUND,
                                            "Execution not admitted");
                                state = create(tx, command.request());
                            } else same(state, command.request());
                            if (command.afterSequence() > state.sequence)
                                throw failure(
                                        DurableException.Code.CONFLICT,
                                        "Replay cursor ahead of source");
                            if (command.kind() == Kind.CANCEL) cancel(state);
                            state.publishedSequence =
                                    Math.min(state.publishedSequence, command.afterSequence());
                            save(state, schedule);
                            boolean runnable =
                                    command.kind() != Kind.QUERY
                                            && !(state.result.state().terminal()
                                                    && state.outputSealed)
                                            && Math.max(state.expiresAt, state.nextAttemptAt)
                                                    <= tx.now();
                            return new Mutation<>(
                                    new Received(key, runnable, state.attempted || state.cancelled),
                                    state.publishedSequence < state.sequence);
                        });
        if (committed.pendingEvents()) publicationHint(key);
        return committed.result();
    }

    public List<Event> pendingEvents(String key, int limit) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("Invalid outbox limit");
        return records.snapshot(
                key,
                tx -> {
                    var state = read(tx);
                    if (state == null || state.publishedSequence >= state.sequence)
                        return List.of();
                    int count = (int) Math.min(limit, state.sequence - state.publishedSequence);
                    var page = tx.parts("event:", eventKey(state.publishedSequence), count);
                    if (page.size() != count)
                        throw failure(DurableException.Code.CONFLICT, "Execution outbox has a gap");
                    return page.stream()
                            .map(part -> DurableJson.convert(part.value(), Event.class))
                            .toList();
                });
    }

    /** Advance only across the contiguous prefix the broker confirmed. */
    public void published(List<Event> events) {
        if (events.isEmpty()) return;
        if (events.size() > 100) throw new IllegalArgumentException("Invalid outbox batch");
        events.forEach(ExecutionMessages::validate);
        transact(
                key(events.get(0).request()),
                (state, now) -> {
                    state.tx.prefetch(
                            events.stream().map(event -> eventKey(event.sequence())).toList());
                    for (var event : events) {
                        same(state, event.request());
                        var original = state.tx.get(eventKey(event.sequence()));
                        if (!DurableJson.hash(event).equals(DurableJson.hash(original)))
                            throw failure(
                                    DurableException.Code.CONFLICT, "Published event changed");
                        if (event.sequence() == state.publishedSequence + 1)
                            state.publishedSequence++;
                    }
                    return null;
                });
    }

    public List<String> keys(String after, int limit) {
        return records.keys(prefix, after, limit);
    }

    @Override
    public List<String> ready(int limit) {
        return records.ready("hands:" + prefix, limit).stream()
                .map(RecordStore.Work::scope)
                .toList();
    }

    @Override
    public List<String> ready(boolean recovery, int limit) {
        return records
                .ready((recovery ? "hands-recovery:" : "hands-start:") + prefix, limit)
                .stream()
                .map(RecordStore.Work::scope)
                .toList();
    }

    @Override
    public OutputPage output(ExecutionRequest request, long offset) {
        if (offset < 0) throw new IllegalArgumentException("Negative output cursor");
        return records.snapshot(
                key(request),
                tx -> {
                    var state = read(tx);
                    if (state == null)
                        throw failure(DurableException.Code.NOT_FOUND, "Execution not admitted");
                    same(state, request);
                    var page = tx.get("output:" + offset);
                    if (page != null) return DurableJson.convert(page, OutputPage.class);
                    if (offset != state.outputOffset)
                        throw failure(
                                DurableException.Code.INVALID, "Use a returned output cursor");
                    return new OutputPage(
                            offset,
                            offset,
                            "",
                            offset,
                            state.outputSealed && state.result.state().terminal(),
                            null);
                });
    }

    @Override
    public Statistics statistics(int limit) {
        if (limit < 1 || limit > 10000)
            throw new IllegalArgumentException("Inspection limit must be 1..10000");
        var keys = keys(null, limit + 1);
        int pending = 0, unknown = 0, publications = 0;
        int ready = 0, leased = 0, awaiting = 0, deferred = 0;
        long pendingAge = 0, publicationAge = 0, readyAge = 0;
        for (var key : keys.stream().limit(limit).toList()) {
            var sample = records.snapshot(key, tx -> inspect(read(tx), tx.now()));
            switch (sample.phase()) {
                case READY -> ready++;
                case LEASED -> leased++;
                case AWAITING_PROVIDER -> awaiting++;
                case DEFERRED -> deferred++;
                case SETTLED -> {}
            }
            if (sample.phase() != QueuePhase.SETTLED) pending++;
            if (sample.unknown()) unknown++;
            if (sample.unpublished()) publications++;
            pendingAge = Math.max(pendingAge, sample.pendingAge());
            publicationAge = Math.max(publicationAge, sample.publicationAge());
            readyAge = Math.max(readyAge, sample.readyAge());
        }
        return new Statistics(
                Math.min(limit, keys.size()),
                keys.size() > limit,
                pending,
                unknown,
                publications,
                pendingAge,
                publicationAge,
                ready,
                leased,
                awaiting,
                deferred,
                readyAge);
    }

    private enum QueuePhase {
        READY,
        LEASED,
        AWAITING_PROVIDER,
        DEFERRED,
        SETTLED
    }

    private record Inspection(
            QueuePhase phase,
            boolean unknown,
            boolean unpublished,
            long pendingAge,
            long publicationAge,
            long readyAge) {}

    private static Inspection inspect(State state, long now) {
        boolean settled = state.result.state().terminal() && state.outputSealed;
        boolean unpublished = state.sequence > state.publishedSequence;
        QueuePhase phase;
        if (settled) phase = QueuePhase.SETTLED;
        else if (state.owner != null && state.expiresAt > now) phase = QueuePhase.LEASED;
        else if (state.nextAttemptAt > now && (!state.attempted || state.consecutiveFailures > 0))
            phase = QueuePhase.DEFERRED;
        else if (state.attempted || state.cancelled) phase = QueuePhase.AWAITING_PROVIDER;
        else phase = QueuePhase.READY;
        long eligibleAt = Math.max(state.createdAt, Math.max(state.nextAttemptAt, state.expiresAt));
        return new Inspection(
                phase,
                state.result.state() == ExecutionState.UNKNOWN,
                unpublished,
                settled ? 0 : Math.max(0, now - state.createdAt),
                unpublished ? Math.max(0, now - state.publicationPendingAt) : 0,
                phase == QueuePhase.READY ? Math.max(0, now - eligibleAt) : 0);
    }

    public List<String> pendingPublications(int limit) {
        return records.ready("hands-events:" + prefix, limit).stream()
                .map(RecordStore.Work::scope)
                .toList();
    }

    private static Work work(String key, State state) {
        return new Work(
                key,
                state.request,
                state.owner,
                state.epoch,
                state.attempted,
                state.cancelled,
                state.result,
                state.outputOffset,
                state.outputSealed);
    }

    public Optional<Work> claim(String key, String owner, Duration lease) {
        return claim(key, null, owner, lease);
    }

    @Override
    public Optional<Work> claim(ExecutionRequest request, String owner, Duration lease) {
        return claim(key(request), request, owner, lease);
    }

    private Optional<Work> claim(
            String key, ExecutionRequest request, String owner, Duration lease) {
        DurableJson.text(owner, "owner");
        if (lease.toMillis() < 100) throw new IllegalArgumentException("Lease must be >= 100ms");
        return transact(
                key,
                (state, now) -> {
                    if (request != null) same(state, request);
                    boolean parked = state.unknownObservations >= state.unknownLimit;
                    if (state.result.state().terminal() && state.outputSealed
                            || state.expiresAt > now
                            || (parked ? request == null : state.nextAttemptAt > now))
                        return Optional.empty();
                    state.owner = owner;
                    state.epoch++;
                    state.expiresAt = now + lease.toMillis();
                    return Optional.of(work(key, state));
                });
    }

    private static void fence(State state, Work work, long now) {
        if (!work.owner().equals(state.owner)
                || state.epoch != work.epoch()
                || state.expiresAt <= now)
            throw failure(DurableException.Code.FENCED, "Worker lease lost");
    }

    public boolean renew(Work work, Duration lease) {
        return transact(
                work.key(),
                (state, now) -> {
                    fence(state, work, now);
                    state.expiresAt = now + lease.toMillis();
                    return state.cancelled;
                });
    }

    public Work begin(Work work, boolean outputEnabled) {
        return transact(
                work.key(),
                (state, now) -> {
                    fence(state, work, now);
                    if (!state.outputConfigured) {
                        state.outputConfigured = true;
                        state.outputEnabled = outputEnabled;
                        state.outputSealed = state.result.state().terminal() || !outputEnabled;
                    } else if (state.outputEnabled != outputEnabled) {
                        throw failure(
                                DurableException.Code.INCOMPATIBLE,
                                "Provider output capability changed");
                    }
                    var before = work(work.key(), state);
                    if (!state.cancelled && !state.result.state().terminal())
                        state.attempted = true;
                    return before;
                });
    }

    private static boolean releaseSettled(State state) {
        if (!state.outputSealed || !state.result.state().terminal()) return false;
        state.owner = null;
        state.expiresAt = 0;
        state.nextAttemptAt = 0;
        return true;
    }

    @Override
    public void denyStart(Work work, String reason) {
        DurableJson.text(reason, "denial reason");
        transact(
                work.key(),
                (state, now) -> {
                    fence(state, work, now);
                    if (state.result.state().terminal()) return null;
                    if (state.attempted)
                        throw failure(DurableException.Code.CONFLICT, "Execution already started");
                    state.outputSealed = true;
                    state.result = new ExecutionResult(ExecutionState.DENIED, null, null, reason);
                    emit(state, publicResult(state), null);
                    return null;
                });
    }

    public boolean appendOutput(Work work, OutputPage page) {
        ExecutionMessages.validate(page);
        return transact(
                work.key(),
                (state, now) -> {
                    fence(state, work, now);
                    if (state.outputSealed || page.offset() != state.outputOffset)
                        throw failure(
                                DurableException.Code.CONFLICT, "Output offset or seal differs");
                    if (page.offset() == page.nextOffset() && !page.terminal()) return false;
                    state.outputOffset = page.nextOffset();
                    state.outputSealed = page.terminal();
                    emit(state, null, page);
                    if (state.outputSealed && state.result.state().terminal())
                        emit(state, publicResult(state), null);
                    return releaseSettled(state);
                });
    }

    public boolean update(Work work, ExecutionResult result) {
        if (result.state() == ExecutionState.NOT_FOUND)
            throw new IllegalArgumentException("Persist UNKNOWN, not NOT_FOUND");
        return transact(
                work.key(),
                (state, now) -> {
                    fence(state, work, now);
                    var observation = result;
                    if (result.state() == ExecutionState.UNKNOWN
                            && work.cancellationRequested() == state.cancelled) {
                        if (state.unknownObservations < state.unknownLimit
                                && ++state.unknownObservations == state.unknownLimit) {
                            observation =
                                    new ExecutionResult(
                                            ExecutionState.UNKNOWN,
                                            result.handle(),
                                            null,
                                            "Automatic recovery paused after "
                                                    + state.unknownLimit
                                                    + " UNKNOWN observations; external"
                                                    + " reconciliation required");
                            System.getLogger(TransactionalExecutionStore.class.getName())
                                    .log(
                                            System.Logger.Level.WARNING,
                                            "Hands execution {0} parked after {1} UNKNOWN"
                                                    + " observations",
                                            state.request.executionId(),
                                            state.unknownLimit);
                        }
                    } else state.unknownObservations = 0;
                    if (state.result.state().terminal()) {
                        if (!state.result.equals(result))
                            throw failure(
                                    DurableException.Code.CONFLICT, "Terminal result changed");
                    } else if (!state.result.equals(observation)) {
                        state.result = observation;
                        if (!result.state().terminal() || state.outputSealed)
                            emit(state, publicResult(state), null);
                    }
                    return releaseSettled(state);
                });
    }

    public void release(Work work, Duration delay) {
        transact(
                work.key(),
                (state, now) -> {
                    fence(state, work, now);
                    state.owner = null;
                    state.expiresAt = 0;
                    state.consecutiveFailures = 0;
                    state.nextAttemptAt = now + delay.toMillis();
                    return null;
                });
    }

    @Override
    public void defer(Work work, Duration minimum, Duration maximum) {
        if (minimum.toMillis() < 1 || maximum.compareTo(minimum) < 0)
            throw new IllegalArgumentException("Invalid retry bounds");
        transact(
                work.key(),
                (state, now) -> {
                    fence(state, work, now);
                    state.consecutiveFailures = Math.min(31, state.consecutiveFailures + 1);
                    long multiplier = 1L << (state.consecutiveFailures - 1);
                    long delay =
                            minimum.toMillis() > maximum.toMillis() / multiplier
                                    ? maximum.toMillis()
                                    : Math.min(maximum.toMillis(), minimum.toMillis() * multiplier);
                    state.owner = null;
                    state.expiresAt = 0;
                    state.nextAttemptAt = now + delay;
                    return null;
                });
    }

    @Override
    public ExecutionResult reconcile(Work work, ExecutionReconciliation reconciliation) {
        DurableProtocol.validate("executionReconciliation", reconciliation);
        return transact(
                work.key(),
                (state, now) -> {
                    same(state, work.request());
                    String receiptKey =
                            "reconciliation:" + DurableJson.hash(reconciliation.requestId());
                    var receipt = state.tx.get(receiptKey);
                    if (receipt != null) {
                        if (!DurableJson.hash(receipt.required("command"))
                                .equals(DurableJson.hash(reconciliation)))
                            throw failure(
                                    DurableException.Code.CONFLICT,
                                    "Reconciliation identity content changed");
                        return publicResult(state);
                    }
                    fence(state, work, now);
                    if (!state.attempted || state.result.state() != ExecutionState.UNKNOWN)
                        throw failure(
                                DurableException.Code.CONFLICT,
                                "Only an UNKNOWN effect can be reconciled");
                    state.result = reconciliation.result();
                    if (!state.outputSealed) {
                        // The external result is verified; absent output bytes must remain an
                        // explicit gap.
                        state.outputSealed = true;
                        emit(
                                state,
                                null,
                                new OutputPage(
                                        state.outputOffset,
                                        state.outputOffset,
                                        "",
                                        state.outputOffset,
                                        true,
                                        "Output unavailable after external reconciliation"));
                    }
                    state.tx.put(
                            receiptKey,
                            DurableJson.value(
                                    Map.of(
                                            "command",
                                            reconciliation,
                                            "owner",
                                            work.owner(),
                                            "epoch",
                                            work.epoch(),
                                            "at",
                                            now)));
                    emit(state, publicResult(state), null);
                    return publicResult(state);
                });
    }

    @Override
    public Optional<ExecutionReconciliation> reconciliation(
            ExecutionRequest request, String requestId) {
        DurableJson.text(requestId, "reconciliation requestId");
        return records.snapshot(
                key(request),
                tx -> {
                    var state = read(tx);
                    if (state == null) return Optional.empty();
                    same(state, request);
                    var receipt = tx.get("reconciliation:" + DurableJson.hash(requestId));
                    return receipt == null
                            ? Optional.empty()
                            : Optional.of(
                                    DurableJson.convert(
                                            receipt.required("command"),
                                            ExecutionReconciliation.class));
                });
    }

    private static DurableException failure(DurableException.Code code, String message) {
        return new DurableException(code, message);
    }
}
