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
import com.fasterxml.jackson.databind.JsonNode;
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
import io.agentscope.durable.store.RecordStore.InitialScope;
import io.agentscope.durable.store.RecordStore.InitialWork;
import io.agentscope.durable.store.RecordStore.Part;
import io.agentscope.durable.store.RecordStore.ScopeSeed;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import jdk.jfr.Enabled;
import jdk.jfr.EventType;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/** Transactional Hands ledger and immutable source event outbox. */
public final class TransactionalExecutionStore implements ExecutionStore {
    private final RecordStore records;
    private final String prefix;
    private final Consumer<String> publications;
    private final OutboxDispatch direct;

    /** Local queue capacity is reserved before borrowing a store connection and transferred after commit. */
    public record OutboxDispatch(
            int capacity,
            int pageSize,
            Duration lease,
            IntConsumer acquire,
            Consumer<ClaimedPublication> submit,
            IntConsumer release) {
        public OutboxDispatch {
            if (capacity < 1 || pageSize < 1 || pageSize > 100 || lease.toMillis() < 100)
                throw new IllegalArgumentException("Invalid publication limits");
            Objects.requireNonNull(acquire);
            Objects.requireNonNull(submit);
            Objects.requireNonNull(release);
        }
    }

    public record Received(String key, boolean runnable, boolean recovery) {}

    public static final class Publication {
        private final long reservedNanos = System.nanoTime();
        private final String token;
        private final List<Event> events;
        private final long pendingAt;

        private Publication(String token, List<Event> events, long pendingAt) {
            this.token = token;
            this.events = List.copyOf(events);
            this.pendingAt = pendingAt;
        }

        /** Local monotonic time at reservation, including time spent waiting for commit. */
        public long reservedNanos() {
            return reservedNanos;
        }

        public List<Event> events() {
            return events;
        }

        public long pendingAt() {
            return pendingAt;
        }
    }

    public record ClaimedPublication(String key, Publication publication) {}

    public record PublicationOutcome(Publication publication, boolean confirmed) {}

    public record Admission(Received received, DurableException failure) {}

    private record Mutation<T>(
            T result, boolean pendingEvents, Publication page, TerminalOutboxEvent timing) {}

    @Name("io.agentscope.DurableHandsTerminalOutbox")
    @Enabled(false)
    @StackTrace(false)
    private static final class TerminalOutboxEvent extends jdk.jfr.Event {
        private static final EventType TYPE = EventType.getEventType(TerminalOutboxEvent.class);

        String executionId;
        String turnId;
        long sequence;

        boolean reserved;

        static TerminalOutboxEvent of(State state, Publication page) {
            if (!TYPE.isEnabled()) return null;
            var event = new TerminalOutboxEvent();
            event.executionId = state.request.executionId();
            event.turnId = state.request.turnId();
            event.sequence = state.sequence;
            event.reserved =
                    page != null
                            && page.events().get(page.events().size() - 1).sequence()
                                    == state.sequence;
            return event;
        }
    }

    public TransactionalExecutionStore(RecordStore records) {
        this.records = records;
        prefix = "execution:";
        publications = key -> {};
        direct = null;
    }

    public TransactionalExecutionStore(RecordStore records, String pool) {
        this(records, pool, key -> {});
    }

    public TransactionalExecutionStore(
            RecordStore records, String pool, Consumer<String> publications) {
        this(records, pool, publications, null);
    }

    public TransactionalExecutionStore(
            RecordStore records,
            String pool,
            Consumer<String> publications,
            OutboxDispatch direct) {
        this.direct = direct;
        this.records = records;
        prefix = "execution-pool:" + DurableJson.hash(DurableJson.text(pool, "pool")) + ":";
        this.publications = Objects.requireNonNull(publications);
    }

    private static final int FORMAT = 4;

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
        public long publicationRetryAt;
        public int consecutiveFailures;
        public boolean outputEnabled;
        public boolean attempted;
        public boolean cancelled;
        public long sequence;
        public long publishedSequence;
        public String publicationOwner;
        public long publicationUntil;
        public long outputOffset;
        public boolean outputSealed = true;
        public boolean outputConfigured;
        public ExecutionResult result =
                new ExecutionResult(ExecutionState.PENDING, null, null, null);
        @JsonIgnore public RecordStore.Transaction tx;
        @JsonIgnore private List<Event> appended;
    }

    private String key(ExecutionRequest request) {
        return prefix + ExecutionMessages.identity(request);
    }

    private static State read(RecordStore.Transaction tx) {
        var state = decode(tx.get(""));
        if (state != null) state.tx = tx;
        return state;
    }

    private static State decode(JsonNode value) {
        if (value == null || value.isNull()) return null;
        var format = value.path("format");
        if (!format.isIntegralNumber() || !format.canConvertToInt() || format.intValue() != FORMAT)
            throw failure(DurableException.Code.INCOMPATIBLE, "Unknown execution format");

        return DurableJson.convert(value, State.class);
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
        boolean settled = state.result.state().terminal() && state.outputSealed;
        boolean recovery = state.attempted || state.cancelled;
        long readyAt = settled ? -1 : Math.max(state.expiresAt, state.nextAttemptAt);
        return new WorkTimes(
                state.publishedSequence < state.sequence
                        ? Math.max(
                                state.publicationPendingAt,
                                Math.max(state.publicationUntil, state.publicationRetryAt))
                        : -1,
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

    private final class DispatchBudget implements AutoCloseable {
        private int remaining;

        DispatchBudget(int count) {
            if (direct != null && count > 0) {
                direct.acquire().accept(count);
                remaining = count;
            }
        }

        void committed(String key, Publication page) {
            if (direct == null) {
                publicationHint(key);
            } else if (page != null) {
                try {
                    direct.submit().accept(new ClaimedPublication(key, page));
                    remaining--;
                } catch (RuntimeException failure) {
                    System.getLogger(TransactionalExecutionStore.class.getName())
                            .log(
                                    System.Logger.Level.WARNING,
                                    "Committed outbox page left for recovery",
                                    failure);
                }
            }
        }

        @Override
        public void close() {
            if (remaining > 0) direct.release().accept(remaining);
        }
    }

    private Publication reserveLocal(State state) {
        // The current publisher will pick up any tail in its cursor transaction.
        if (direct == null
                || Math.max(state.publicationUntil, state.publicationRetryAt) > state.tx.now())
            return null;
        int count = (int) Math.min(direct.pageSize(), state.sequence - state.publishedSequence);
        int older =
                (int)
                        Math.min(
                                count,
                                state.sequence - state.appended.size() - state.publishedSequence);
        var events = readEvents(state, state.publishedSequence, older);
        events.addAll(state.appended.subList(0, count - older));
        return reservePage(state, events, direct.lease(), state.tx.now());
    }

    private <T> T transact(String key, BiFunction<State, Long, T> change) {
        return mutate(key, null, false, (state, created) -> change.apply(state, state.tx.now()));
    }

    private <T> T writeEvents(String key, BiFunction<State, Long, T> change) {
        return mutate(key, null, true, (state, created) -> change.apply(state, state.tx.now()));
    }

    private <T> T mutate(
            String key,
            ExecutionRequest initial,
            boolean mayEmit,
            BiFunction<State, Boolean, T> change) {
        try (var capacity = new DispatchBudget(mayEmit ? 1 : 0)) {
            var committed =
                    records.transaction(
                            key,
                            tx -> {
                                var state = read(tx);
                                var previous = workTimes(state);
                                boolean created = state == null;
                                if (created && initial == null)
                                    throw failure(
                                            DurableException.Code.NOT_FOUND, "Execution not found");
                                long sequence = created ? 0 : state.sequence;
                                if (created) state = initialState(initial, tx.now());
                                if (mayEmit && direct != null) state.appended = new ArrayList<>(2);
                                if (created) {
                                    state.tx = tx;
                                    storeEvent(
                                            state,
                                            ExecutionMessages.event(
                                                    initial, state.sequence, publicResult(state)));
                                }
                                boolean cancelled = state.cancelled;
                                var value = change.apply(state, created);
                                boolean pending = state.sequence > sequence;
                                var page = pending ? reserveLocal(state) : null;
                                if (initial == null
                                        || created
                                        || pending
                                        || cancelled != state.cancelled) save(state, previous);
                                var timing =
                                        pending
                                                        && state.outputSealed
                                                        && state.result.state().terminal()
                                                ? TerminalOutboxEvent.of(state, page)
                                                : null;
                                return new Mutation<>(value, pending, page, timing);
                            });
            if (committed.timing() != null) committed.timing().commit();
            if (committed.pendingEvents()) capacity.committed(key, committed.page());
            return committed.result();
        }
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

    private static State initialState(ExecutionRequest request, long now) {
        var state = new State();
        state.createdAt = now;
        state.publicationPendingAt = now;
        state.request = request;
        state.digest = DurableJson.hash(request);
        state.sequence = 1;
        return state;
    }

    /** Create independent execution ledgers in one durable admission batch. */
    public List<Admission> admitBatch(List<ExecutionRequest> requests) {
        if (direct != null && requests.size() > direct.capacity()) {
            var results = new ArrayList<Admission>(requests.size());
            for (int from = 0; from < requests.size(); ) {
                int end = from + Math.min(direct.capacity(), requests.size() - from);
                results.addAll(admitBatch(requests.subList(from, end)));
                from = end;
            }
            return results;
        }
        var unique = new LinkedHashMap<String, ExecutionRequest>();
        for (var request : requests) unique.putIfAbsent(key(request), request);
        Map<String, JsonNode> existing;
        try (var capacity = new DispatchBudget(unique.size())) {
            var pages = new LinkedHashMap<String, Publication>();
            existing =
                    records.createScopes(
                            unique.entrySet().stream()
                                    .map(
                                            e ->
                                                    new ScopeSeed(
                                                            e.getKey(),
                                                            now ->
                                                                    seed(
                                                                            e.getKey(),
                                                                            e.getValue(),
                                                                            now,
                                                                            pages)))
                                    .toList(),
                            "hands.admit-batch");
            unique.keySet().stream()
                    .filter(key -> !existing.containsKey(key))
                    .forEach(key -> capacity.committed(key, pages.get(key)));
        }
        var offered = new HashSet<String>();
        return requests.stream()
                .map(
                        request -> {
                            String key = key(request);
                            try {
                                var prior = existing.get(key);
                                if (prior != null) same(decode(prior), request);
                                else if (unique.get(key) != request
                                        && !DurableJson.hash(unique.get(key))
                                                .equals(DurableJson.hash(request)))
                                    throw failure(
                                            DurableException.Code.CONFLICT,
                                            "Execution identity content changed");
                                return new Admission(
                                        new Received(key, prior == null && offered.add(key), false),
                                        null);
                            } catch (DurableException rejected) {
                                return new Admission(null, rejected);
                            }
                        })
                .toList();
    }

    private InitialScope seed(
            String key, ExecutionRequest request, long now, Map<String, Publication> pages) {
        var state = initialState(request, now);
        var event = ExecutionMessages.event(request, state.sequence, publicResult(state));
        if (direct != null) pages.put(key, reservePage(state, List.of(event), direct.lease(), now));
        var ready = workTimes(state);
        String id = request.executionId();
        var empty = DurableJson.value(null);
        return new InitialScope(
                DurableJson.value(state),
                List.of(new Part(eventKey(state.sequence), DurableJson.value(event))),
                List.of(
                        new InitialWork("hands-events:" + prefix, id, ready.publication(), empty),
                        new InitialWork("hands-start:" + prefix, id, ready.start(), empty),
                        new InitialWork(
                                "hands:" + prefix,
                                id,
                                ready.available(),
                                DurableJson.value(request.call().executor()))));
    }

    private static String eventKey(long sequence) {
        return "event:" + String.format("%020d", sequence);
    }

    private static void emit(State state, ExecutionResult result, OutputPage output) {
        if (state.publishedSequence == state.sequence) state.publicationPendingAt = state.tx.now();
        if (output != null) state.tx.put("output:" + output.offset(), DurableJson.value(output));
        storeEvent(state, ExecutionMessages.event(state.request, ++state.sequence, result, output));
    }

    private static void storeEvent(State state, Event event) {
        state.tx.put(eventKey(event.sequence()), DurableJson.value(event));
        if (state.appended != null) state.appended.add(event);
    }

    public ExecutionResult admit(ExecutionRequest request) {
        return mutate(
                key(request),
                request,
                true,
                (state, created) -> {
                    if (!created) same(state, request);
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
        state.cancelled = true;
        state.nextAttemptAt = 0;
        if (!state.attempted && !state.result.state().terminal()) {
            state.result = new ExecutionResult(ExecutionState.CANCELLED, null, null, null);
            state.outputSealed = true;
            emit(state, publicResult(state), null);
        }
    }

    public Received receive(Command command) {
        ExecutionMessages.validate(command);
        String key = key(command.request());
        return mutate(
                key,
                command.request(),
                true,
                (state, created) -> {
                    if (!created) same(state, command.request());
                    if (command.kind() == Kind.CANCEL
                            && !state.cancelled
                            && (!state.result.state().terminal() || !state.outputSealed))
                        cancel(state);
                    boolean runnable =
                            !(state.result.state().terminal() && state.outputSealed)
                                    && Math.max(state.expiresAt, state.nextAttemptAt)
                                            <= state.tx.now();
                    return new Received(key, runnable, state.attempted || state.cancelled);
                });
    }

    public List<Event> pendingEvents(String key, int limit) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("Invalid outbox limit");
        return records.snapshot(key, tx -> pending(read(tx), limit));
    }

    private static List<Event> pending(State state, int limit) {
        return state == null || state.publishedSequence == state.sequence
                ? List.of()
                : readEvents(
                        state,
                        state.publishedSequence,
                        (int) Math.min(limit, state.sequence - state.publishedSequence));
    }

    private static List<String> eventKeys(long after, int count) {
        var keys = new ArrayList<String>(count);
        for (int i = 1; i <= count; i++) keys.add(eventKey(after + i));
        return keys;
    }

    private static List<Event> readEvents(State state, long after, int count) {
        var keys = eventKeys(after, count);
        state.tx.prefetch(keys);
        var events = new ArrayList<Event>(count);
        for (var key : keys) {
            var value = state.tx.get(key);
            if (value == null)
                throw failure(DurableException.Code.CONFLICT, "Execution outbox has a gap");
            events.add(DurableJson.convert(value, Event.class));
        }
        return events;
    }

    public Optional<Publication> claimPublication(String key, int limit, Duration lease) {
        if (limit < 1 || limit > 100 || lease.toMillis() < 100)
            throw new IllegalArgumentException("Invalid publication limits");
        return records.transaction(
                key, tx -> Optional.ofNullable(claimPublication(tx, limit, lease)));
    }

    /** Select and lease distinct ready executions in the same storage transaction. */
    public List<ClaimedPublication> claimPublications(int slots, int limit, Duration lease) {
        if (limit < 1 || limit > 100 || lease.toMillis() < 100)
            throw new IllegalArgumentException("Invalid publication limits");
        return records.claimReady(
                "hands-events:" + prefix,
                slots,
                root -> {
                    long after = root.path("publishedSequence").asLong();
                    return eventKeys(
                            after, (int) Math.min(limit, root.path("sequence").asLong() - after));
                },
                (work, tx) -> {
                    var result = claimPublication(tx, limit, lease);
                    return result == null ? null : new ClaimedPublication(work.scope(), result);
                });
    }

    private Publication claimPublication(RecordStore.Transaction tx, int limit, Duration lease) {
        var state = read(tx);
        if (state == null || Math.max(state.publicationUntil, state.publicationRetryAt) > tx.now())
            return null;
        var events = pending(state, limit);
        if (events.isEmpty()) return null;
        var previous = workTimes(state);
        var page = reservePage(state, events, lease, tx.now());
        save(state, previous);
        return page;
    }

    private static Publication reservePage(
            State state, List<Event> events, Duration lease, long now) {
        state.publicationOwner = UUID.randomUUID().toString();
        state.publicationUntil = Math.addExact(now, lease.toMillis());
        return new Publication(state.publicationOwner, events, state.publicationPendingAt);
    }

    public boolean finishPublication(Publication publication, boolean confirmed) {
        return finishPublications(List.of(new PublicationOutcome(publication, confirmed))).get(0);
    }

    /** Commit publication cursors together without extending the network send's transaction. */
    public List<Boolean> finishPublications(List<PublicationOutcome> outcomes) {
        return finish(outcomes, 0, Duration.ZERO).stream().map(CursorUpdate::more).toList();
    }

    private record CursorUpdate(boolean more, Optional<Publication> next) {}

    /** Transfer the confirmed page's capacity to the next contiguous page in the same commit. */
    public List<Optional<Publication>> finishAndContinue(
            List<PublicationOutcome> outcomes, int limit, Duration lease) {
        if (limit < 1 || limit > 100 || lease.toMillis() < 100)
            throw new IllegalArgumentException("Invalid publication limits");
        return finish(outcomes, limit, lease).stream().map(CursorUpdate::next).toList();
    }

    private List<CursorUpdate> finish(
            List<PublicationOutcome> outcomes, int limit, Duration lease) {
        var indexed = new LinkedHashMap<String, PublicationOutcome>();
        var order =
                outcomes.stream()
                        .map(
                                outcome -> {
                                    var events = outcome.publication().events();
                                    var key = key(events.get(0).request());
                                    if (indexed.putIfAbsent(key, outcome) != null)
                                        throw new IllegalArgumentException(
                                                "Duplicate publication scope");
                                    return key;
                                })
                        .toList();
        var sorted = order.stream().sorted().toList();
        var values =
                records.mutateScopes(
                        sorted,
                        "hands.finish-publications",
                        (key, tx) -> {
                            var outcome = indexed.get(key);
                            var publication = outcome.publication();
                            var state = read(tx);
                            if (state == null || !publication.token.equals(state.publicationOwner))
                                return new CursorUpdate(false, Optional.empty());
                            var previous = workTimes(state);
                            // The current lease identifies the immutable slice read at claim time.
                            if (outcome.confirmed())
                                advancePublication(
                                        state,
                                        publication.events().stream()
                                                .map(Event::sequence)
                                                .toList());
                            state.publicationOwner = null;
                            state.publicationUntil = 0;
                            boolean more =
                                    outcome.confirmed() && state.publishedSequence < state.sequence;
                            var next =
                                    more && limit > 0
                                            ? reservePage(
                                                    state, pending(state, limit), lease, tx.now())
                                            : null;
                            save(state, previous);
                            return new CursorUpdate(more, Optional.ofNullable(next));
                        });
        var byKey = new LinkedHashMap<String, CursorUpdate>();
        for (int i = 0; i < sorted.size(); i++) byKey.put(sorted.get(i), values.get(i));
        return order.stream().map(byKey::get).toList();
    }

    /** Renew only the immutable pages still owned by this queue. Stale tokens cannot renew a successor. */
    public List<Boolean> renewPublications(List<ClaimedPublication> pages, Duration lease) {
        if (lease.toMillis() < 100) throw new IllegalArgumentException("Invalid publication lease");
        var tokens = new LinkedHashMap<String, HashSet<String>>();
        for (var page : pages)
            tokens.computeIfAbsent(page.key(), key -> new HashSet<>())
                    .add(page.publication().token);
        var keys = tokens.keySet().stream().sorted().toList();
        var renewed =
                records.mutateScopes(
                        keys,
                        "hands.renew-publications",
                        (key, tx) -> {
                            var state = read(tx);
                            if (state == null || !tokens.get(key).contains(state.publicationOwner))
                                return Optional.<String>empty();
                            var previous = workTimes(state);
                            state.publicationUntil = Math.addExact(tx.now(), lease.toMillis());
                            save(state, previous);
                            return Optional.of(state.publicationOwner);
                        });
        var result = new LinkedHashMap<String, Optional<String>>();
        for (int i = 0; i < keys.size(); i++) result.put(keys.get(i), renewed.get(i));
        return pages.stream()
                .map(
                        page ->
                                result.get(page.key())
                                        .filter(page.publication().token::equals)
                                        .isPresent())
                .toList();
    }

    /** Advance only across the contiguous prefix the broker confirmed. */
    public void published(List<Event> events) {
        if (events.isEmpty()) return;
        transact(
                key(events.get(0).request()),
                (state, now) -> {
                    rememberPublished(state, events);
                    return null;
                });
    }

    private static void rememberPublished(State state, List<Event> events) {
        if (events.size() > 100) throw new IllegalArgumentException("Invalid outbox batch");
        state.tx.prefetch(events.stream().map(event -> eventKey(event.sequence())).toList());
        for (var event : events) {
            same(state, event.request());
            var original = state.tx.get(eventKey(event.sequence()));
            if (!DurableJson.hash(event).equals(DurableJson.hash(original)))
                throw failure(DurableException.Code.CONFLICT, "Published event changed");
        }
        advancePublication(state, events.stream().map(Event::sequence).toList());
    }

    private static void advancePublication(State state, List<Long> offsets) {
        for (long offset : offsets) {
            if (offset == state.publishedSequence + 1) {
                state.publishedSequence++;
                state.publicationRetryAt = 0;
            }
        }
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

    /** Keep unconfirmed events for replay while allowing other executions to publish first. */
    public void deferPublication(String key, Duration delay) {
        transact(
                key,
                (state, now) -> {
                    if (state.publishedSequence < state.sequence)
                        state.publicationRetryAt = Math.addExact(now, delay.toMillis());
                    return null;
                });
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
                    if (state.result.state().terminal() && state.outputSealed
                            || state.expiresAt > now
                            || state.nextAttemptAt > now) return Optional.empty();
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
        writeEvents(
                work.key(),
                (state, now) -> {
                    fence(state, work, now);
                    if (state.result.state().terminal()) return null;
                    if (state.attempted)
                        throw failure(DurableException.Code.CONFLICT, "Execution already started");
                    state.outputSealed = true;
                    state.result = new ExecutionResult(ExecutionState.DENIED, null, null, reason);
                    emit(state, publicResult(state), null);
                    releaseSettled(state);
                    return null;
                });
    }

    public boolean appendOutput(Work work, OutputPage page) {
        ExecutionMessages.validate(page);
        return writeEvents(
                work.key(),
                (state, now) -> {
                    fence(state, work, now);
                    appendOutput(state, page);
                    return releaseSettled(state);
                });
    }

    private static void appendOutput(State state, OutputPage page) {
        if (state.outputSealed || page.offset() != state.outputOffset)
            throw failure(DurableException.Code.CONFLICT, "Output offset or seal differs");
        if (page.offset() == page.nextOffset() && !page.terminal()) return;
        state.outputOffset = page.nextOffset();
        state.outputSealed = page.terminal();
        emit(state, null, page);
        if (state.outputSealed && state.result.state().terminal())
            emit(state, publicResult(state), null);
    }

    public boolean update(Work work, ExecutionResult result) {
        return update(work, result, null);
    }

    @Override
    public boolean update(Work work, ExecutionResult result, OutputPage page) {
        if (result.state() == ExecutionState.NOT_FOUND)
            throw new IllegalArgumentException("Persist UNKNOWN, not NOT_FOUND");
        if (page != null) ExecutionMessages.validate(page);
        return writeEvents(
                work.key(),
                (state, now) -> {
                    fence(state, work, now);
                    if (state.result.state().terminal()) {
                        if (!state.result.equals(result))
                            throw failure(
                                    DurableException.Code.CONFLICT, "Terminal result changed");
                    } else if (!state.result.equals(result)) {
                        state.result = result;
                        if (!result.state().terminal() || state.outputSealed)
                            emit(state, publicResult(state), null);
                    }
                    if (page != null) appendOutput(state, page);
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
        return writeEvents(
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
