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
import java.util.function.Consumer;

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
    private final Consumer<ExecuteBatch> dispatch;
    private final Consumer<Command> control;
    private final long retryMillis;
    private final long responseMillis;
    private final LiveEvents liveEvents;

    public QueuedExecutor(
            String name,
            RecordStore records,
            SessionBackend backend,
            Consumer<ExecuteBatch> dispatch,
            Consumer<Command> control,
            Duration retry,
            Duration responseTimeout,
            LiveEvents liveEvents) {
        this.name = DurableJson.text(name, "executor name");
        prefix = "queued:v5:" + DurableJson.hash(name) + ":";
        this.records = Objects.requireNonNull(records);
        this.backend = Objects.requireNonNull(backend);
        this.dispatch = Objects.requireNonNull(dispatch);
        this.control = Objects.requireNonNull(control);
        this.liveEvents = Objects.requireNonNull(liveEvents);
        retryMillis = retry.toMillis();
        responseMillis = responseTimeout.toMillis();
        if (retryMillis < 1 || responseMillis < 1)
            throw new IllegalArgumentException(
                    "Retry interval and response timeout must be positive");
    }

    private static final int FORMAT = 5;

    public static final class State {
        public int format = FORMAT;
        public ExecutionRequest request;
        public String digest;
        public String batchId;
        public boolean cancelled;
        public long nextSendAt;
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

    private void save(RecordStore.Transaction tx, State state) {
        String id = state.request.executionId();
        tx.put(stateKey(id), DurableJson.value(state));
        boolean pending =
                state.receivedSequence > state.deliveredSequence
                        && tx.get(eventKey(id, state.deliveredSequence + 1)) != null;
        tx.schedule(
                prefix,
                id,
                state.result.state().terminal() ? -1 : pending ? 0 : state.nextSendAt,
                DurableJson.value(null));
    }

    public Capabilities capabilities() {
        return new Capabilities(true, true, true, true);
    }

    public ExecutionResult startExecution(ExecutionRequest request) {
        return stageBatch(List.of(request)).get(0);
    }

    private record Staged(List<ExecutionResult> results, ExecuteBatch publication) {}

    public List<ExecutionResult> stageBatch(List<ExecutionRequest> requests) {
        var batch = ExecutionMessages.batch(requests);
        ExecutionMessages.validate(batch);
        return records.transaction(
                key(requests.get(0)), tx -> stageBatch(tx, requests, false).results());
    }

    public ExecuteBatch stageBatch(Lease lease, List<ExecutionRequest> requests) {
        ExecutionMessages.validate(ExecutionMessages.batch(requests));
        key(requests.get(0));
        return backend.stageExecutionBatch(
                lease,
                requests,
                capabilities(),
                (tx, pending) -> stageBatch(tx, pending, true).publication());
    }

    /** The repair deadline and identity are already persisted by the staging transaction. */
    public void publish(ExecuteBatch batch) {
        dispatch.accept(batch);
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
        ExecuteBatch batch = null;
        if (!additions.isEmpty()) {
            batch =
                    ExecutionMessages.batch(
                            additions.stream().map(state -> state.request).toList());
            tx.put(batchKey(batch.batchId()), DurableJson.value(batch));
            for (var state : additions) {
                state.batchId = batch.batchId();
                if (publishNow) state.nextSendAt = Math.addExact(tx.now(), retryMillis);
                save(tx, state);
            }
        }
        return new Staged(
                states.stream().map(state -> state.result).toList(), publishNow ? batch : null);
    }

    public ExecutionResult cancel(ExecutionRequest request, String handle) {
        ExecutionMessages.validate(ExecutionMessages.command(Kind.CANCEL, request));
        return records.transaction(
                key(request),
                tx -> {
                    var state = read(tx, request.executionId());
                    if (state == null) state = create(request);
                    else same(state, request);
                    if (!state.cancelled) {
                        state.cancelled = true;
                        state.nextSendAt = 0;
                    }
                    save(tx, state);
                    return state.result;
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

    private String eventKey(String id, long sequence) {
        return prefix + "event:" + id + ":" + sequence;
    }

    public void receive(Event event) {
        ExecutionMessages.validate(event);
        var request = event.request();
        key(request);
        deliver(request.thread(), request.executionId(), event);
    }

    private void deliver(ThreadKey thread, String id, Event arriving) {
        var update =
                backend.acceptExecutionEvents(
                        thread,
                        tx -> {
                            var state = read(tx, id);
                            if (state == null)
                                throw failure(
                                        DurableException.Code.NOT_FOUND,
                                        "Unsolicited execution event");
                            if (arriving != null) {
                                same(state, arriving.request());
                                if (arriving.sequence() <= state.deliveredSequence)
                                    return List.of(arriving);
                                if (state.result.state().terminal())
                                    throw failure(
                                            DurableException.Code.CONFLICT,
                                            "Event after terminal outcome");
                                if (arriving.sequence() <= state.receivedSequence) {
                                    var buffered = tx.get(eventKey(id, arriving.sequence()));
                                    if (buffered != null) {
                                        if (!DurableJson.hash(buffered)
                                                .equals(DurableJson.hash(arriving)))
                                            throw failure(
                                                    DurableException.Code.CONFLICT,
                                                    "Event sequence content changed");
                                        return List.of();
                                    }
                                }
                                state.receivedSequence =
                                        Math.max(state.receivedSequence, arriving.sequence());
                                if (arriving.sequence() > state.deliveredSequence + 1) {
                                    tx.put(
                                            eventKey(id, arriving.sequence()),
                                            DurableJson.value(arriving));
                                    state.nextSendAt = 0;
                                    save(tx, state);
                                    return List.of();
                                }
                            }
                            var accepted = new ArrayList<Event>();
                            Event current = arriving;
                            while (accepted.size() < 100) {
                                if (current == null) {
                                    String part = eventKey(id, state.deliveredSequence + 1);
                                    var buffered = tx.get(part);
                                    if (buffered == null) break;
                                    current = DurableJson.convert(buffered, Event.class);
                                    tx.put(part, null);
                                }
                                if (current.result() != null) state.result = current.result();
                                state.deliveredSequence = current.sequence();
                                accepted.add(current);
                                current = null;
                                if (state.receivedSequence <= state.deliveredSequence) break;
                            }
                            if (!accepted.isEmpty()) {
                                if (state.receivedSequence > state.deliveredSequence)
                                    state.nextSendAt = 0;
                                else if (!state.cancelled)
                                    state.nextSendAt = Math.addExact(tx.now(), responseMillis);
                                save(tx, state);
                            }
                            return accepted;
                        });
        for (var event : update.accepted())
            if (event.output() != null && !event.output().data().isEmpty()) preview(event);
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
        for (var work : records.ready(prefix, 100)) advance(work.scope(), work.workId(), errors);
    }

    /** Publishes any newly staged or due work for this execution after the caller's commit. */
    public void tick(ExecutionRequest request, Consumer<Throwable> errors) {
        advance(key(request), request.executionId(), errors);
    }

    private void advance(String key, String id, Consumer<Throwable> errors) {
        try {
            var send = records.transaction(key, tx -> preparePublication(tx, id));
            if (send != null) send.run();
        } catch (RuntimeException failure) {
            errors.accept(failure);
        }
    }

    private Runnable preparePublication(RecordStore.Transaction tx, String id) {
        var state = read(tx, id);
        if (state == null || state.result.state().terminal()) return null;
        boolean ahead = state.receivedSequence > state.deliveredSequence;
        if (ahead && tx.get(eventKey(id, state.deliveredSequence + 1)) != null)
            return () -> deliver(state.request.thread(), id, null);
        if (state.nextSendAt > tx.now()) return null;
        if (!state.cancelled && state.receivedSequence == 0) {
            var batch = reserveBatch(tx, state.batchId);
            return () -> dispatch.accept(batch);
        }
        var kind = state.cancelled ? Kind.CANCEL : Kind.QUERY;
        state.nextSendAt =
                Math.addExact(
                        tx.now(), kind == Kind.QUERY && !ahead ? responseMillis : retryMillis);
        save(tx, state);
        var command = ExecutionMessages.command(kind, state.request, state.deliveredSequence);
        return () -> control.accept(command);
    }

    private ExecuteBatch reserveBatch(RecordStore.Transaction tx, String batchId) {
        var batch = DurableJson.convert(tx.get(batchKey(batchId)), ExecuteBatch.class);
        var eligible = new ArrayList<ExecutionRequest>();
        long nextSend = Math.addExact(tx.now(), retryMillis);
        for (var request : batch.requests()) {
            var state = read(tx, request.executionId());
            if (state.cancelled) continue;
            eligible.add(request);
            if (state.receivedSequence == 0 && !state.result.state().terminal()) {
                state.nextSendAt = nextSend;
                save(tx, state);
            }
        }
        return eligible.size() == batch.requests().size()
                ? batch
                : ExecutionMessages.batch(eligible);
    }

    private static DurableException failure(DurableException.Code code, String message) {
        return new DurableException(code, message);
    }
}
