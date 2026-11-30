/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.durable;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableException.Code;
import io.agentscope.durable.store.ModelOutputStore;
import io.agentscope.durable.store.RecordStore;
import io.agentscope.durable.store.RecordStore.Transaction;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Function;

/** Fenced model output is scoped by call. The first output and completion can wake its Thread atomically. */
public final class TransactionalModelExecutionStore implements ModelExecutionStore {
    private final RecordStore records;
    private final ModelOutputStore outputs;
    private final Wakeups wakeups;

    public TransactionalModelExecutionStore(
            RecordStore records, ModelOutputStore outputs, Wakeups wakeups) {
        this.records = Objects.requireNonNull(records, "records");
        this.outputs = Objects.requireNonNull(outputs, "outputs");
        this.wakeups = Objects.requireNonNull(wakeups, "wakeups");
    }

    static final class State {
        public String route;
        public String requestDigest;
        public String worker;
        public long epoch;
        public long expiresAt;
        public boolean started;
        public long nextSequence;
        public long progressAt;
        public Outcome outcome;
    }

    private record Index(JsonNode locator, String digest, long nextSequence) {}

    private record IndexedBatch(long firstSequence, Index index) {}

    private record Window(View view, List<IndexedBatch> batches) {}

    private record Claim(Lease lease, ProgressUpdate progress) {}

    private record ProgressUpdate(Progress progress, boolean turnReady) {}

    @Override
    public Wakeups wakeups() {
        return wakeups;
    }

    @Override
    public void submit(Request request) {
        Key key = request.key();
        String digest = DurableJson.hash(request);
        boolean admitted =
                withThread(
                        key,
                        (thread, tx) -> {
                            var state = load(tx, key);
                            if (state != null) {
                                if (!digest.equals(state.requestDigest))
                                    throw new DurableException(
                                            Code.CONFLICT, "Model request changed");
                                return false;
                            }
                            requireActive(thread, key);
                            state = new State();
                            state.route = request.route();
                            state.requestDigest = digest;
                            tx.put(part(key) + "request", DurableJson.value(request));
                            save(tx, key, state);
                            return true;
                        });
        if (admitted) notifyChange(key);
    }

    @Override
    public View query(Key key) {
        return records.snapshot(key.storageKey(), tx -> view(load(tx, key), tx.now()));
    }

    private static View view(State state, long now) {
        if (state == null) return null;
        Status status =
                state.outcome != null
                        ? state.outcome.status()
                        : state.expiresAt > now ? Status.RUNNING : Status.PENDING;
        return new View(status, state.epoch, state.nextSequence, state.outcome, state.progressAt);
    }

    @Override
    public OutputWindow readWindow(Key key, long generation, long firstSequence, int limit) {
        if (generation < 0 || firstSequence < 0 || limit < 1 || limit > 32)
            throw new IllegalArgumentException("Invalid model output window");
        var window =
                records.snapshot(
                        key.storageKey(),
                        tx -> {
                            var view = view(load(tx, key), tx.now());
                            var indexes = new ArrayList<IndexedBatch>();
                            if (view != null
                                    && (generation == 0 || generation == view.generation())) {
                                long next = firstSequence;
                                while (indexes.size() < limit && next < view.nextSequence()) {
                                    var part = tx.get(batchPart(key, view.generation(), next));
                                    if (part == null) break;
                                    var index = DurableJson.convert(part, Index.class);
                                    indexes.add(new IndexedBatch(next, index));
                                    if (index.nextSequence() <= next) break;
                                    next = index.nextSequence();
                                }
                            }
                            return new Window(view, indexes);
                        });
        return new OutputWindow(
                window.view(),
                window.batches().stream()
                        .map(
                                batch ->
                                        readIndexed(
                                                key,
                                                window.view().generation(),
                                                batch.firstSequence(),
                                                batch.index()))
                        .toList());
    }

    @Override
    public List<Key> ready(String route, int limit) {
        DurableJson.text(route, "model route");
        return records.ready(queue(route), limit).stream()
                .map(work -> DurableJson.convert(work.value(), Key.class))
                .toList();
    }

    @Override
    public Optional<Lease> claim(Key key, String workerId, Duration duration) {
        DurableJson.text(workerId, "worker ID");
        long millis = leaseMillis(duration);
        var claimed =
                withThread(
                        key,
                        (thread, tx) -> {
                            var state = load(tx, key);
                            if (state == null
                                    || state.outcome != null
                                    || state.expiresAt > tx.now()) return new Claim(null, null);
                            if (!TransactionalSessionBackend.modelTurnActive(thread, key)) {
                                state.outcome =
                                        new Outcome(Status.CANCELLED, "Turn cancelled", false);
                            } else if (state.started) {
                                state.outcome =
                                        new Outcome(
                                                Status.UNKNOWN,
                                                "Worker lost after provider start",
                                                false);
                                TransactionalSessionBackend.modelOutputReady(thread, key);
                            } else {
                                state.worker = workerId;
                                state.epoch = Math.addExact(state.epoch, 1);
                                state.expiresAt = Math.addExact(tx.now(), millis);
                                save(tx, key, state);
                                var request =
                                        DurableJson.convert(
                                                tx.get(part(key) + "request"), Request.class);
                                return new Claim(new Lease(request, workerId, state.epoch), null);
                            }
                            save(tx, key, state);
                            return new Claim(
                                    null,
                                    progress(key, state, state.outcome.status() == Status.UNKNOWN));
                        });
        if (claimed.progress() != null) notifyProgress(claimed.progress());
        return Optional.ofNullable(claimed.lease());
    }

    @Override
    public void renew(Lease lease, Duration duration) {
        long millis = leaseMillis(duration);
        update(lease, (tx, state, key) -> state.expiresAt = Math.addExact(tx.now(), millis));
    }

    @Override
    public void begin(Lease lease) {
        update(
                lease,
                (tx, state, key) -> {
                    if (state.started)
                        throw new DurableException(Code.CONFLICT, "Model provider already started");
                    state.started = true;
                });
    }

    @Override
    public void append(Lease lease, Batch batch) {
        writeBatch(lease, batch, null);
    }

    @Override
    public void complete(Lease lease, Batch batch, Outcome outcome) {
        writeBatch(lease, batch, Objects.requireNonNull(outcome, "outcome"));
    }

    private void writeBatch(Lease lease, Batch batch, Outcome outcome) {
        if (!lease.request().key().equals(batch.key()) || lease.epoch() != batch.generation())
            throw new DurableException(Code.INVALID, "Batch belongs to another model execution");
        var key = batch.key();
        String digest = DurableJson.hash(batch);
        // External I/O is outside the metadata transaction. Only the fenced index makes it visible.
        var locator = Objects.requireNonNull(outputs.write(batch), "output locator");
        String part = batchPart(key, batch.generation(), batch.firstSequence());
        BiFunction<Transaction, Transaction, ProgressUpdate> append =
                (thread, tx) -> {
                    var state = load(tx, key);
                    var old = tx.get(part);
                    if (old != null) {
                        if (!digest.equals(DurableJson.convert(old, Index.class).digest()))
                            throw new DurableException(Code.CONFLICT, "Model batch changed");
                        if (outcome == null
                                || state != null
                                        && state.epoch == lease.epoch()
                                        && outcome.equals(state.outcome)) return null;
                    }
                    requireOwner(lease, state, tx);
                    if (thread != null) requireActive(thread, key);
                    if (!state.started)
                        throw new DurableException(Code.CONFLICT, "Model provider has not started");
                    boolean turnReady = outcome != null || old == null && state.nextSequence == 0;
                    if (old == null) {
                        if (batch.firstSequence() != state.nextSequence)
                            throw new DurableException(
                                    Code.CONFLICT, "Model batch is out of sequence");
                        tx.put(
                                part,
                                DurableJson.value(
                                        new Index(locator, digest, batch.nextSequence())));
                        state.nextSequence = batch.nextSequence();
                        state.progressAt = tx.now();
                    } else if (batch.nextSequence() != state.nextSequence) {
                        throw new DurableException(
                                Code.CONFLICT, "Model completion is not at the end of the stream");
                    }
                    if (outcome != null) state.outcome = outcome;
                    if (turnReady) TransactionalSessionBackend.modelOutputReady(thread, key);
                    save(tx, key, state);
                    return progress(key, state, turnReady);
                };
        ProgressUpdate committed =
                batch.firstSequence() == 0 || outcome != null
                        ? withThread(key, append)
                        : transaction(key, tx -> append.apply(null, tx));
        if (committed != null) notifyProgress(committed);
    }

    @Override
    public Batch readOutput(Key key, long generation, long firstSequence) {
        var index =
                records.snapshot(
                        key.storageKey(),
                        tx -> {
                            var value = tx.get(batchPart(key, generation, firstSequence));
                            return value == null ? null : DurableJson.convert(value, Index.class);
                        });
        return index == null ? null : readIndexed(key, generation, firstSequence, index);
    }

    private Batch readIndexed(Key key, long generation, long firstSequence, Index index) {
        var batch = outputs.read(index.locator());
        if (!key.equals(batch.key())
                || generation != batch.generation()
                || firstSequence != batch.firstSequence()
                || !index.digest().equals(DurableJson.hash(batch)))
            throw new DurableException(
                    Code.INVALID, "Model batch does not match the committed index");
        return batch;
    }

    @Override
    public void complete(Lease lease, Outcome outcome) {
        Objects.requireNonNull(outcome, "outcome");
        var key = lease.request().key();
        ProgressUpdate committed =
                withThread(
                        key,
                        (thread, tx) -> {
                            var state = load(tx, key);
                            if (state != null
                                    && state.epoch == lease.epoch()
                                    && outcome.equals(state.outcome)) return null;
                            requireOwner(lease, state, tx);
                            requireActive(thread, key);
                            if (outcome.status() == Status.SUCCEEDED && !state.started)
                                throw new DurableException(
                                        Code.CONFLICT, "Model provider has not started");
                            state.outcome = outcome;
                            TransactionalSessionBackend.modelOutputReady(thread, key);
                            save(tx, key, state);
                            return progress(key, state, true);
                        });
        if (committed != null) notifyProgress(committed);
    }

    private interface Change {
        void apply(Transaction tx, State state, Key key);
    }

    private void update(Lease lease, Change change) {
        var key = lease.request().key();
        withThread(
                key,
                (thread, tx) -> {
                    var state = load(tx, key);
                    requireOwner(lease, state, tx);
                    requireActive(thread, key);
                    change.apply(tx, state, key);
                    save(tx, key, state);
                    return null;
                });
    }

    private static void requireOwner(Lease lease, State state, Transaction tx) {
        if (state == null
                || state.outcome != null
                || state.expiresAt <= tx.now()
                || state.epoch != lease.epoch()
                || !lease.workerId().equals(state.worker))
            throw new DurableException(Code.FENCED, "Model Worker lease lost");
    }

    private static void requireActive(Transaction tx, Key key) {
        if (!TransactionalSessionBackend.modelTurnActive(tx, key))
            throw new DurableException(Code.FENCED, "Model Turn is terminal or cancelling");
    }

    private <T> T transaction(Key key, Function<Transaction, T> action) {
        return records.transaction(key.storageKey(), action);
    }

    private <T> T withThread(Key key, BiFunction<Transaction, Transaction, T> action) {
        return records.transaction(
                key.thread().storageKey(),
                thread -> action.apply(thread, thread.scope(key.storageKey())));
    }

    private static State load(Transaction tx, Key key) {
        var value = tx.get(part(key) + "state");
        return value == null ? null : DurableJson.convert(value, State.class);
    }

    private static void save(Transaction tx, Key key, State state) {
        tx.put(part(key) + "state", DurableJson.value(state));
        tx.schedule(
                queue(state.route),
                DurableJson.hash(key),
                state.outcome != null ? -1 : state.worker == null ? tx.now() : state.expiresAt,
                DurableJson.value(key));
    }

    private static long leaseMillis(Duration duration) {
        long millis = duration.toMillis();
        if (millis < 100) throw new IllegalArgumentException("Model Worker lease must be >= 100ms");
        return millis;
    }

    private static String queue(String route) {
        return "model-execution:" + DurableJson.hash(route);
    }

    private static String part(Key key) {
        return "model-execution:" + DurableJson.hash(key) + ":";
    }

    private static String batchPart(Key key, long generation, long seq) {
        return part(key) + "batch:" + generation + ":" + seq;
    }

    private static ProgressUpdate progress(Key key, State state, boolean turnReady) {
        return new ProgressUpdate(
                new Progress(key, state.epoch, state.nextSequence, state.outcome != null),
                turnReady);
    }

    private void notifyProgress(ProgressUpdate update) {
        var progress = update.progress();
        try {
            wakeups.publishModel(progress);
        } catch (RuntimeException error) {
            NotifyingSessionBackend.logFailure(progress.key().thread().session(), error);
        }
        if (update.turnReady()) {
            try {
                wakeups.publish(progress.key().thread());
            } catch (RuntimeException error) {
                NotifyingSessionBackend.logFailure(progress.key().thread().session(), error);
            }
        }
    }

    private void notifyChange(Key key) {
        try {
            wakeups.publish(key.thread().session());
        } catch (RuntimeException failure) {
            System.getLogger(TransactionalModelExecutionStore.class.getName())
                    .log(
                            System.Logger.Level.WARNING,
                            "Model wakeup failed; polling remains active",
                            failure);
        }
    }
}
