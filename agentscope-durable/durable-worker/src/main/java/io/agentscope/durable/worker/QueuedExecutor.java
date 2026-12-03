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

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.Lease;
import io.agentscope.durable.DurableTypes.LiveEvent;
import io.agentscope.durable.DurableTypes.OutputPage;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ToolOutputDelta;
import io.agentscope.durable.ExecutionMessages;
import io.agentscope.durable.ExecutionMessages.Command;
import io.agentscope.durable.ExecutionMessages.Event;
import io.agentscope.durable.ExecutionMessages.ExecuteBatch;
import io.agentscope.durable.ExecutionMessages.Kind;
import io.agentscope.durable.Executor;
import io.agentscope.durable.LiveEvents;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.store.RecordStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Caller-side Executor with a persistent transport inbox/outbox, hosted by a Brain or backend service.
 * Delivers execution events to SessionBackend; does not execute tools or start a Hands worker.
 * Broker ACK follows inbox admission and contiguous delivery.
 */
public final class QueuedExecutor implements Executor {
    private final String name;
    private final String prefix;
    private final RecordStore records;
    private final SessionBackend backend;
    private final Consumer<Publication> dispatch;
    private final Consumer<Command> control;
    private final long retryMillis;
    private final long publicationLeaseMillis;
    private final LiveEvents liveEvents;

    public QueuedExecutor(
            String name,
            RecordStore records,
            SessionBackend backend,
            Consumer<Publication> dispatch,
            Consumer<Command> control,
            Duration retry,
            Duration publicationLease,
            LiveEvents liveEvents) {
        this.name = DurableJson.text(name, "executor name");
        prefix = "queued:v6:" + DurableJson.hash(name) + ":";
        this.records = Objects.requireNonNull(records);
        this.backend = Objects.requireNonNull(backend);
        this.dispatch = Objects.requireNonNull(dispatch);
        this.control = Objects.requireNonNull(control);
        this.liveEvents = Objects.requireNonNull(liveEvents);
        retryMillis = retry.toMillis();
        publicationLeaseMillis = publicationLease.toMillis();
        if (retryMillis < 1 || publicationLeaseMillis < 1)
            throw new IllegalArgumentException(
                    "Retry interval and publication lease must be positive");
    }

    private static final int FORMAT = 6;

    public static final class State {
        public int format = FORMAT;
        public ExecutionRequest request;
        public String digest;
        public String batchId;
        public boolean cancelled;
        public boolean dispatchConfirmed;
        public long nextSendAt;
        public long nextCancelAt;
        public long receivedSequence;
        public long deliveredSequence;
        public ExecutionResult result;
    }

    private String key(ExecutionRequest request) {
        if (!name.equals(request.call().executor()))
            throw failure(DurableException.Code.INCOMPATIBLE, "Executor route differs");
        return request.thread().storageKey();
    }

    private String stateKey(String id) {
        return prefix + "state:" + id;
    }

    private String batchKey(String id) {
        return prefix + "batch:" + id;
    }

    private State read(RecordStore.Transaction tx, String id) {
        var value = tx.get(stateKey(id));
        if (value == null || value.isNull()) return null;
        var format = value.path("format");
        if (!format.isIntegralNumber() || !format.canConvertToInt() || format.intValue() != FORMAT)
            throw failure(DurableException.Code.INCOMPATIBLE, "Unknown queue format");

        return DurableJson.convert(value, State.class);
    }

    private static void same(State state, ExecutionRequest request) {
        if (!state.digest.equals(DurableJson.hash(request)))
            throw failure(DurableException.Code.CONFLICT, "Execution identity content changed");
    }

    private boolean save(RecordStore.Transaction tx, State state) {
        String id = state.request.executionId();
        tx.put(stateKey(id), DurableJson.value(state));
        boolean pending =
                state.receivedSequence > state.deliveredSequence
                        && tx.get(eventKey(id, state.deliveredSequence + 1)) != null;
        boolean terminal = state.result.state().terminal();
        long sendAt = state.cancelled || state.dispatchConfirmed ? -1 : state.nextSendAt;
        tx.schedule(prefix, id, terminal ? -1 : pending ? 0 : sendAt, DurableJson.value(null));
        if (state.cancelled)
            tx.schedule(
                    prefix + "cancel:",
                    id,
                    terminal ? -1 : state.nextCancelAt,
                    DurableJson.value(null));
        return pending && !terminal;
    }

    public Capabilities capabilities() {
        return new Capabilities(true, true, true, true);
    }

    public ExecutionResult startExecution(ExecutionRequest request) {
        return stageBatch(List.of(request)).get(0);
    }

    /** A persisted reservation for one send attempt. Its deadline fences delayed failure callbacks. */
    public record Publication(ExecuteBatch batch, long deadline) {}

    public record Staged(List<ExecutionResult> results, Publication publication) {}

    public List<ExecutionResult> stageBatch(List<ExecutionRequest> requests) {
        var batch = ExecutionMessages.batch(requests);
        ExecutionMessages.validate(batch);
        return records.transaction(
                key(requests.get(0)), tx -> stageBatch(tx, requests, false).results());
    }

    /** Stage a directly submitted command and its first publication in one transaction. */
    public Staged stageExecution(ExecutionRequest request) {
        var requests = List.of(request);
        ExecutionMessages.validate(ExecutionMessages.batch(requests));
        return records.transaction(key(request), tx -> stageBatch(tx, requests, true));
    }

    public Publication stageBatch(Lease lease, List<ExecutionRequest> requests) {
        ExecutionMessages.validate(ExecutionMessages.batch(requests));
        key(requests.get(0));
        return backend.stageExecutionBatch(
                lease,
                requests,
                capabilities(),
                (tx, pending) -> stageBatch(tx, pending, true).publication());
    }

    /** The repair deadline and identity are already persisted by the staging transaction. */
    public void publish(Publication publication) {
        publish(publication, dispatch);
    }

    private void publish(Publication publication, Consumer<Publication> send) {
        try {
            send.accept(publication);
        } catch (RuntimeException failure) {
            try {
                publicationFailed(publication);
            } catch (RuntimeException reschedulingFailure) {
                failure.addSuppressed(reschedulingFailure);
            }
            throw failure;
        }
    }

    /** Release this attempt for retry after an unsuccessful or unconfirmed publication. */
    public void publicationFailed(Publication publication) {
        var batch = publication.batch();
        records.transaction(
                key(batch.requests().get(0)),
                tx -> {
                    for (var request : batch.requests()) {
                        var state = read(tx, request.executionId());
                        if (state == null
                                || state.cancelled
                                || state.dispatchConfirmed
                                || state.nextSendAt != publication.deadline()) continue;
                        state.nextSendAt = Math.addExact(tx.now(), retryMillis);
                        save(tx, state);
                    }
                    return null;
                });
    }

    /** Record broker confirmation without treating it as Hands admission. */
    public void acknowledge(ExecuteBatch batch) {
        records.transaction(
                key(batch.requests().get(0)),
                tx -> {
                    for (var request : batch.requests()) {
                        var state = read(tx, request.executionId());
                        if (state == null || state.cancelled || state.dispatchConfirmed) continue;
                        same(state, request);
                        state.dispatchConfirmed = true;
                        save(tx, state);
                    }
                    return null;
                });
    }

    private Staged stageBatch(
            RecordStore.Transaction tx, List<ExecutionRequest> requests, boolean publishNow) {
        var states = new ArrayList<State>();
        var additions = new ArrayList<State>();
        for (var request : requests) {
            var state = read(tx, request.executionId());
            if (state == null) {
                state = create(request);
                additions.add(state);
            } else same(state, request);
            states.add(state);
        }
        Publication publication = null;
        if (!additions.isEmpty()) {
            var batch =
                    ExecutionMessages.batch(
                            additions.stream().map(state -> state.request).toList());
            tx.put(batchKey(batch.batchId()), DurableJson.value(batch));
            long deadline = publishNow ? Math.addExact(tx.now(), publicationLeaseMillis) : 0;
            for (var state : additions) {
                state.batchId = batch.batchId();
                state.nextSendAt = deadline;
                save(tx, state);
            }
            if (publishNow) publication = new Publication(batch, deadline);
        }
        return new Staged(states.stream().map(state -> state.result).toList(), publication);
    }

    public ExecutionResult cancel(ExecutionRequest request, String handle) {
        return cancel(request, false).result();
    }

    public record Cancellation(ExecutionResult result, Command command) {}

    /** Stage the cancellation and reserve its first send before releasing the Thread transaction. */
    public Cancellation stageCancellation(ExecutionRequest request) {
        return cancel(request, true);
    }

    private Cancellation cancel(ExecutionRequest request, boolean publishNow) {
        var command = ExecutionMessages.command(Kind.CANCEL, request);
        ExecutionMessages.validate(command);
        return records.transaction(
                key(request),
                tx -> {
                    var state = read(tx, request.executionId());
                    if (state == null) state = create(request);
                    else same(state, request);
                    boolean send = false;
                    if (!state.cancelled) {
                        state.cancelled = true;
                        send = publishNow && !state.result.state().terminal();
                        state.nextCancelAt =
                                send ? Math.addExact(tx.now(), publicationLeaseMillis) : 0;
                        save(tx, state);
                    }
                    return new Cancellation(state.result, send ? command : null);
                });
    }

    private static State create(ExecutionRequest request) {
        var state = new State();
        state.request = request;
        state.digest = DurableJson.hash(request);
        state.result =
                new ExecutionResult(ExecutionState.PENDING, request.executionId(), null, null);
        return state;
    }

    public ExecutionResult query(ExecutionRequest request, String handle) {
        return records.snapshot(
                key(request),
                tx -> {
                    var state = read(tx, request.executionId());
                    if (state == null) return ExecutionResult.missing();
                    same(state, request);
                    return state.result;
                });
    }

    /** Stop sending the cancellation once its publication is confirmed by the broker. */
    public void acknowledgeCancellation(Command command) {
        var request = command.request();
        records.transaction(
                key(request),
                tx -> {
                    var state = read(tx, request.executionId());
                    if (state != null && state.cancelled && state.nextCancelAt >= 0) {
                        same(state, request);
                        state.nextCancelAt = -1;
                        save(tx, state);
                    }
                    return null;
                });
    }

    private String eventKey(String id, long sequence) {
        String number = Long.toString(sequence);
        return prefix + "event:" + id + ":" + "0".repeat(16 - number.length()) + number;
    }

    public void receive(Event event) {
        receive(List.of(event));
    }

    /** Persist a transport batch in one Thread transaction. Return whether buffered events can still be applied. */
    public boolean receive(List<Event> events) {
        if (events.isEmpty() || events.size() > 100)
            throw new IllegalArgumentException("Invalid execution event batch size");
        var request = events.get(0).request();
        key(request);
        long sequence = events.get(0).sequence();
        for (var event : events) {
            ExecutionMessages.validate(event);
            if (!event.request().equals(request) || event.sequence() != sequence++)
                throw failure(DurableException.Code.INVALID, "Execution batch is not contiguous");
        }
        return deliver(request.thread(), request.executionId(), events);
    }

    /** Finish applying a contiguous buffered tail using the identity of the received message. */
    public void drainReceived(ExecutionRequest request) {
        while (deliver(request.thread(), request.executionId(), List.of())) {
            // Each transaction advances at most one page.
        }
    }

    private boolean deliver(ThreadKey thread, String id, List<Event> arriving) {
        var drainDue = new AtomicBoolean();
        var update =
                backend.acceptExecutionEvents(
                        thread,
                        tx -> {
                            var state = read(tx, id);
                            if (state == null)
                                throw failure(
                                        DurableException.Code.NOT_FOUND,
                                        "Unsolicited execution event");
                            var accepted = new ArrayList<Event>();
                            long previousDelivered = state.deliveredSequence;
                            long previousReceived = state.receivedSequence;
                            for (var event : arriving) {
                                same(state, event.request());
                                if (event.sequence() <= state.deliveredSequence) {
                                    // The backend verifies the original digest before discarding
                                    // it.
                                    accepted.add(event);
                                    continue;
                                }
                                if (state.result.state().terminal())
                                    throw failure(
                                            DurableException.Code.CONFLICT,
                                            "Event after terminal outcome");
                                String part = eventKey(id, event.sequence());
                                var buffered =
                                        event.sequence() <= state.receivedSequence
                                                ? tx.get(part)
                                                : null;
                                if (buffered != null
                                        && !DurableJson.hash(buffered)
                                                .equals(DurableJson.hash(event)))
                                    throw failure(
                                            DurableException.Code.CONFLICT,
                                            "Event sequence content changed");
                                state.receivedSequence =
                                        Math.max(state.receivedSequence, event.sequence());
                                if (event.sequence() > state.deliveredSequence + 1) {
                                    if (buffered == null) tx.put(part, DurableJson.value(event));
                                } else {
                                    if (buffered != null) tx.put(part, null);
                                    apply(state, accepted, event);
                                }
                            }
                            while (state.receivedSequence > state.deliveredSequence
                                    && accepted.size() < 100) {
                                String part = eventKey(id, state.deliveredSequence + 1);
                                var buffered = tx.get(part);
                                if (buffered == null) break;
                                tx.put(part, null);
                                apply(state, accepted, DurableJson.convert(buffered, Event.class));
                            }
                            boolean progressed = previousDelivered != state.deliveredSequence;
                            if (progressed || previousReceived != state.receivedSequence) {
                                state.dispatchConfirmed = true;
                                drainDue.set(save(tx, state));
                            }
                            return accepted;
                        });
        for (var event : update.accepted())
            if (event.output() != null && !event.output().data().isEmpty()) preview(event);
        return drainDue.get();
    }

    private static void apply(State state, List<Event> accepted, Event event) {
        if (event.result() != null) state.result = event.result();
        state.deliveredSequence = event.sequence();
        accepted.add(event);
    }

    private void preview(Event event) {
        var request = event.request();
        var origin = request.call().origin();
        var page = event.output();
        try {
            liveEvents.publish(
                    new LiveEvent(
                            "1",
                            event.eventId(),
                            request.session(),
                            request.thread().threadId(),
                            request.turnId(),
                            origin == null ? null : origin.runId(),
                            origin == null ? null : origin.stepId(),
                            System.currentTimeMillis(),
                            ToolOutputDelta.TYPE,
                            DurableJson.value(
                                    new ToolOutputDelta(
                                            request.call().callId(),
                                            request.executionId(),
                                            1,
                                            0,
                                            page.offset(),
                                            page.nextOffset(),
                                            page.data()))));
        } catch (RuntimeException error) {
            System.getLogger(QueuedExecutor.class.getName())
                    .log(System.Logger.Level.WARNING, "Tool output preview unavailable", error);
        }
    }

    public OutputPage output(ExecutionRequest request, long offset) {
        key(request);
        return backend.toolOutput(
                request.thread(), request.turnId(), request.executionId(), offset);
    }

    public void tick(Consumer<Throwable> errors) {
        repairCancellations(
                pending -> {
                    pending.publish(control);
                    return true;
                },
                errors);
        repairCommands(
                pending -> {
                    pending.publish(dispatch);
                    return true;
                },
                errors);
    }

    /** Recheck and reserve the current durable work only after the transport admits this callback. */
    @FunctionalInterface
    public interface PendingSend<T> {
        void publish(Consumer<T> sender);
    }

    public void repairCommands(
            Predicate<PendingSend<Publication>> admit, Consumer<Throwable> errors) {
        repair(
                prefix,
                100,
                admit,
                errors,
                (work, sender) -> advance(work.scope(), work.workId(), sender, null));
    }

    public void repairCancellations(
            Predicate<PendingSend<Command>> admit, Consumer<Throwable> errors) {
        repair(
                prefix + "cancel:",
                16,
                admit,
                errors,
                (work, sender) -> advance(work.scope(), work.workId(), null, sender));
    }

    private <T> void repair(
            String queue,
            int limit,
            Predicate<PendingSend<T>> admit,
            Consumer<Throwable> errors,
            BiConsumer<RecordStore.Work, Consumer<T>> process) {
        for (var work : records.ready(queue, limit)) {
            try {
                if (!admit.test(sender -> process.accept(work, sender))) return;
            } catch (RuntimeException failure) {
                errors.accept(failure);
            }
        }
    }

    /** Publishes any newly staged or due work for this execution after the caller's commit. */
    public void tick(ExecutionRequest request, Consumer<Throwable> errors) {
        try {
            advance(key(request), request.executionId(), dispatch, control);
        } catch (RuntimeException failure) {
            errors.accept(failure);
        }
    }

    private void advance(
            String key, String id, Consumer<Publication> send, Consumer<Command> cancel) {
        var action = records.transaction(key, tx -> preparePublication(tx, id, send, cancel));
        if (action != null) action.run();
    }

    private Runnable preparePublication(
            RecordStore.Transaction tx,
            String id,
            Consumer<Publication> send,
            Consumer<Command> cancel) {
        var state = read(tx, id);
        if (state == null || state.result.state().terminal()) return null;
        boolean ahead = state.receivedSequence > state.deliveredSequence;
        long now = tx.now();
        if (cancel != null
                && state.cancelled
                && state.nextCancelAt >= 0
                && state.nextCancelAt <= now) {
            state.nextCancelAt = Math.addExact(now, publicationLeaseMillis);
            save(tx, state);
            var command = ExecutionMessages.command(Kind.CANCEL, state.request);
            return () -> cancel.accept(command);
        }
        if (send == null) return null;
        if (ahead && tx.get(eventKey(id, state.deliveredSequence + 1)) != null)
            return () -> deliver(state.request.thread(), id, List.of());
        if (!state.cancelled && !state.dispatchConfirmed && state.nextSendAt <= now) {
            var publication = reserveBatch(tx, state.batchId, now);
            return () -> publish(publication, send);
        }
        return null;
    }

    private Publication reserveBatch(RecordStore.Transaction tx, String batchId, long now) {
        var batch = DurableJson.convert(tx.get(batchKey(batchId)), ExecuteBatch.class);
        var eligible = new ArrayList<ExecutionRequest>();
        long deadline = Math.addExact(now, publicationLeaseMillis);
        for (var request : batch.requests()) {
            var state = read(tx, request.executionId());
            if (state.cancelled
                    || state.dispatchConfirmed
                    || state.result.state().terminal()
                    || state.nextSendAt > now) continue;
            eligible.add(request);
            state.nextSendAt = deadline;
            save(tx, state);
        }
        var sending =
                eligible.size() == batch.requests().size()
                        ? batch
                        : ExecutionMessages.batch(eligible);
        return new Publication(sending, deadline);
    }

    private static DurableException failure(DurableException.Code code, String message) {
        return new DurableException(code, message);
    }
}
