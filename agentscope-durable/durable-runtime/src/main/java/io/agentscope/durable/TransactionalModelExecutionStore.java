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
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/** Fenced completion of a model call publishes the result and wakes its Thread atomically. */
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

    private static final int FORMAT = 1;

    static final class State {
        public int format = FORMAT;
        public String route;
        public String requestDigest;
        public String worker;
        public long epoch;
        public long expiresAt;
        public boolean started;
        public JsonNode resultLocator;
        public String completionDigest;
        public Outcome outcome;
    }

    private record Lookup(State state, long now) {}

    private record Claim(Lease lease, boolean wakeThread) {}

    @Override
    public Wakeups wakeups() {
        return wakeups;
    }

    @Override
    public AutoCloseable subscribeReady(String route, Consumer<Optional<Key>> listener) {
        if (wakeups instanceof Notifications signals)
            return signals.subscribeModels(
                    records, route, key -> listener.accept(Optional.of(key)));
        return ModelExecutionStore.super.subscribeReady(route, listener);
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
        if (admitted && wakeups instanceof Notifications signals)
            notifyChange(() -> signals.modelSubmitted(request.route(), key));
        else if (admitted) notifyChange(() -> wakeups.publish(key.thread()));
    }

    @Override
    public View query(Key key) {
        var lookup = records.snapshot(key.storageKey(), tx -> new Lookup(load(tx, key), tx.now()));
        var state = lookup.state();
        if (state == null) return null;
        var outcome = state.outcome;
        JsonNode response = null;
        if (state.resultLocator != null && !state.resultLocator.isNull()) {
            var result = outputs.read(state.resultLocator);
            if (!key.equals(result.key())
                    || state.epoch != result.generation()
                    || !state.completionDigest.equals(DurableJson.hash(List.of(outcome, result))))
                throw new DurableException(
                        Code.INVALID, "Model result does not match its durable reference");
            response = result.response();
        }
        if (outcome != null && outcome.status() == Status.SUCCEEDED && response == null)
            throw new DurableException(Code.INVALID, "Completed model result is missing");
        var status =
                outcome == null
                        ? state.expiresAt <= lookup.now() ? Status.PENDING : Status.RUNNING
                        : outcome.status();
        return new View(status, state.epoch, outcome, response);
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
        return claimInternal(key, null, workerId, duration);
    }

    @Override
    public Optional<Lease> claim(Key key, String route, String workerId, Duration duration) {
        return claimInternal(key, DurableJson.text(route, "model route"), workerId, duration);
    }

    private Optional<Lease> claimInternal(
            Key key, String route, String workerId, Duration duration) {
        DurableJson.text(workerId, "worker ID");
        long millis = leaseMillis(duration);
        var claimed =
                withThread(
                        key,
                        (thread, tx) -> {
                            var state = load(tx, key);
                            if (state == null
                                    || (route != null && !route.equals(state.route))
                                    || state.outcome != null
                                    || state.expiresAt > tx.now()) return new Claim(null, false);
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
                                return new Claim(new Lease(request, workerId, state.epoch), false);
                            }
                            save(tx, key, state);
                            return new Claim(null, state.outcome.status() == Status.UNKNOWN);
                        });
        if (claimed.wakeThread()) notifyChange(() -> wakeups.publish(key.thread()));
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
    public void complete(Lease lease, Outcome outcome, JsonNode response) {
        Objects.requireNonNull(outcome);
        if ((outcome.status() == Status.SUCCEEDED) != (response != null && !response.isNull()))
            throw new IllegalArgumentException("A successful model execution requires one result");
        var key = lease.request().key();
        var result =
                outcome.status() == Status.SUCCEEDED
                        ? new Result(key, lease.epoch(), response)
                        : null;
        var digest = DurableJson.hash(result == null ? List.of(outcome) : List.of(outcome, result));
        // Staged content is immutable and does not become visible before the fenced commit.
        var locator = result == null ? null : Objects.requireNonNull(outputs.write(result));
        boolean changed =
                withThread(
                        key,
                        (thread, tx) -> {
                            var state = load(tx, key);
                            if (state != null
                                    && state.epoch == lease.epoch()
                                    && lease.workerId().equals(state.worker)
                                    && digest.equals(state.completionDigest)) return false;
                            requireOwner(lease, state, tx);
                            requireActive(thread, key);
                            if (result != null && !state.started)
                                throw new DurableException(
                                        Code.CONFLICT, "Model provider has not started");
                            state.outcome = outcome;
                            state.resultLocator = locator;
                            state.completionDigest = digest;
                            TransactionalSessionBackend.modelOutputReady(thread, key);
                            save(tx, key, state);
                            return true;
                        });
        if (changed) notifyChange(() -> wakeups.publish(key.thread()));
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

    private <T> T withThread(Key key, BiFunction<Transaction, Transaction, T> action) {
        return records.transaction(
                key.thread().storageKey(),
                thread -> action.apply(thread, thread.scope(key.storageKey())));
    }

    private static State load(Transaction tx, Key key) {
        var value = tx.get(part(key) + "state");
        if (value == null) return null;
        var format = value.path("format");
        if (!format.isIntegralNumber() || !format.canConvertToInt() || format.intValue() != FORMAT)
            throw new DurableException(Code.INCOMPATIBLE, "Unknown model execution state format");
        return DurableJson.convert(value, State.class);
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

    private static void notifyChange(Runnable notification) {
        try {
            notification.run();
        } catch (RuntimeException failure) {
            System.getLogger(TransactionalModelExecutionStore.class.getName())
                    .log(
                            System.Logger.Level.WARNING,
                            "Model wakeup failed; polling remains active",
                            failure);
        }
    }
}
