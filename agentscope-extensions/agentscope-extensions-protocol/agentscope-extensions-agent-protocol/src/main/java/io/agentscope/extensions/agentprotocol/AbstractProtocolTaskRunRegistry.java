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
package io.agentscope.extensions.agentprotocol;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Distributed {@link ProtocolTaskRunRegistry} built on a compare-and-set store.
 *
 * <p>This class exists so that a multi-instance deployment writes an adapter, not a protocol. It
 * implements every rule the interface documents and leaves exactly one thing to the deployment:
 * {@link ProtocolTaskRunStore}, a CAS key/value primitive. Redis, etcd, or a table with optimistic
 * locking all map onto it in a few dozen lines.
 *
 * <p><strong>What the base class gets right, so subclasses do not have to.</strong>
 *
 * <ul>
 *   <li><strong>Fencing by {@code leaseId}.</strong> {@link #renew} and {@link #release} only touch
 *       an entry whose {@code leaseId} still matches. An expired lease that was taken over is never
 *       extended or deleted by its former owner, which is what stops two runs from executing the
 *       same task.
 *   <li><strong>Cancel intent survives a missing lease.</strong> {@link #requestCancel} writes an
 *       intent-only entry when nobody holds the task yet. This is the single requirement most
 *       hand-written implementations miss, and missing it makes a cancel that arrives a few
 *       milliseconds early disappear silently.
 *   <li><strong>Intent is carried into the next acquisition.</strong> {@link #tryAcquire} adopts a
 *       recorded intent, so the run sees it in its pre-start check and never spends a model call.
 *       {@link InMemoryProtocolTaskRunRegistry} follows the same rule for its process-local
 *       implementation so a cancel that arrives before acquisition is still visible to the run.
 *   <li><strong>Release removes the row.</strong> A released lease leaves nothing behind, so the
 *       store does not accumulate one row per task id forever.
 * </ul>
 *
 * <p><strong>Keys.</strong> Every {@code String} parameter is already a lease key built by the
 * protocol layer (for example {@code task:<length>:<id>}), not a raw task id. This class therefore
 * uses it verbatim as the store key; re-deriving one would silently address a different row. {@link
 * ProtocolTaskLease#taskId()} carries the same key, which is why {@link #renew} and {@link #release}
 * need no separate lookup key.
 *
 * <p><strong>Expiry is logical.</strong> The store has no TTL contract, so every entry carries
 * {@code expiresAt} and reads as absent past it. Rows are only physically removed by {@link
 * #release} or {@link #delete}; a deployment on a store without native TTL should sweep stale keys
 * by prefix, which is safe because intent-only rows carry a short deadline.
 *
 * <p><strong>Thread model.</strong> Methods are synchronous and may perform backend I/O; callers
 * already run them off the event loop. No method blocks waiting for another instance.
 *
 * @see ProtocolTaskRunStore
 * @see InMemoryProtocolTaskRunRegistry
 */
public abstract class AbstractProtocolTaskRunRegistry implements ProtocolTaskRunRegistry {

    private static final Logger log =
            LoggerFactory.getLogger(AbstractProtocolTaskRunRegistry.class);

    /** How long an intent-only entry stays readable when nobody owns the task. */
    private static final Duration DEFAULT_INTENT_TTL = Duration.ofMinutes(5);

    private static final Duration DEFAULT_LEASE_TTL = Duration.ofMinutes(1);

    private static final int MAX_CAS_ATTEMPTS = 8;

    private final ProtocolTaskRunStore store;
    private final Clock clock;
    private final Duration intentTtl;

    /** Handlers are process-local by definition: only this instance can interrupt its own run. */
    private final Map<String, Runnable> cancelHandlers = new ConcurrentHashMap<>();

    protected AbstractProtocolTaskRunRegistry(ProtocolTaskRunStore store) {
        this(store, Clock.systemUTC(), DEFAULT_INTENT_TTL);
    }

    protected AbstractProtocolTaskRunRegistry(
            ProtocolTaskRunStore store, Clock clock, Duration intentTtl) {
        this.store = Objects.requireNonNull(store, "store");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.intentTtl =
                intentTtl == null || intentTtl.isZero() || intentTtl.isNegative()
                        ? DEFAULT_INTENT_TTL
                        : intentTtl;
    }

    /**
     * Identifier this instance reports as lease owner; it must be stable for the process lifetime
     * and unique among instances.
     */
    protected abstract String ownerId();

    /**
     * Whether leases are shared with other processes. A distributed base class reports {@code true};
     * override only for a single-process deployment that happens to use a shared store.
     */
    @Override
    public boolean isDistributed() {
        return true;
    }

    @Override
    public Optional<ProtocolTaskLease> tryAcquire(String taskKey, Duration leaseTtl) {
        Objects.requireNonNull(taskKey, "taskKey");
        Instant now = clock.instant();
        Instant expiresAt = now.plus(positiveOr(leaseTtl));
        String leaseId = UUID.randomUUID().toString();

        for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
            Optional<ProtocolTaskRunEntry> raw = store.load(taskKey);
            Optional<ProtocolTaskRunEntry> live = raw.filter(entry -> !entry.isExpired(now));
            if (live.isPresent() && live.get().isLiveLease(now)) {
                return Optional.empty();
            }
            // An intent recorded before this acquisition is honoured, not discarded: it is the only
            // reason an intent-only entry exists. An expired row is replaced, not adopted, so its
            // intent is not carried forward.
            ProtocolTaskRunEntry next =
                    live.map(entry -> entry.withLease(ownerId(), leaseId, expiresAt, true))
                            .orElseGet(
                                    () ->
                                            new ProtocolTaskRunEntry(
                                                    ownerId(), leaseId, expiresAt, false, null));
            // The expected value must be the stored row, expired or not: CAS compares against what
            // is actually there, so overwriting a stale lease requires naming it.
            if (store.compareAndSet(taskKey, raw.orElse(null), next)) {
                return Optional.of(new ProtocolTaskLease(taskKey, ownerId(), leaseId, expiresAt));
            }
        }
        log.warn(
                "Giving up acquiring run lease for {} after {} attempts",
                taskKey,
                MAX_CAS_ATTEMPTS);
        return Optional.empty();
    }

    @Override
    public boolean renew(ProtocolTaskLease lease, Duration leaseTtl) {
        if (lease == null) {
            return false;
        }
        Instant now = clock.instant();
        Instant expiresAt = now.plus(positiveOr(leaseTtl));

        for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
            Optional<ProtocolTaskRunEntry> current = read(lease.taskId(), now);
            if (current.isEmpty()) {
                return false;
            }
            ProtocolTaskRunEntry entry = current.get();
            if (!lease.leaseId().equals(entry.leaseId())) {
                // Ownership moved: report the loss instead of extending a lease we no longer hold.
                return false;
            }
            if (store.compareAndSet(lease.taskId(), entry, entry.withExpiry(expiresAt))) {
                return true;
            }
        }
        log.warn(
                "Giving up renewing run lease for {} after {} attempts",
                lease.taskId(),
                MAX_CAS_ATTEMPTS);
        return false;
    }

    @Override
    public void release(ProtocolTaskLease lease) {
        if (lease == null) {
            return;
        }
        Instant now = clock.instant();

        for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
            Optional<ProtocolTaskRunEntry> current = read(lease.taskId(), now);
            if (current.isEmpty()) {
                return;
            }
            ProtocolTaskRunEntry entry = current.get();
            if (!lease.leaseId().equals(entry.leaseId())) {
                // Already taken over: deleting here would erase the new owner's lease.
                return;
            }
            if (store.compareAndSet(lease.taskId(), entry, null)) {
                return;
            }
        }
        log.warn(
                "Giving up releasing run lease for {} after {} attempts",
                lease.taskId(),
                MAX_CAS_ATTEMPTS);
    }

    @Override
    public Optional<ProtocolTaskLease> find(String taskKey) {
        if (taskKey == null) {
            return Optional.empty();
        }
        Instant now = clock.instant();
        return read(taskKey, now)
                .filter(entry -> entry.isLiveLease(now))
                .map(
                        entry ->
                                new ProtocolTaskLease(
                                        taskKey,
                                        entry.ownerId(),
                                        entry.leaseId(),
                                        entry.expiresAt()));
    }

    @Override
    public void bindCancelHandler(String taskKey, Runnable handler) {
        if (taskKey == null || handler == null) {
            return;
        }
        cancelHandlers.put(taskKey, handler);
    }

    @Override
    public void unbindCancelHandler(String taskKey) {
        if (taskKey != null) {
            cancelHandlers.remove(taskKey);
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>The intent is written to the shared store <em>before</em> any delivery attempt, and it is
     * written even when no lease exists. That ordering is what makes a cancel durable: if this
     * instance dies right after returning, the owner still finds the intent by polling.
     *
     * @return whether the intent was delivered, merely retained for the next acquisition, or could
     *     not be recorded
     */
    @Override
    public CancelRequestResult requestCancel(String taskKey) {
        if (taskKey == null) {
            return CancelRequestResult.NOT_RECORDED;
        }
        Instant now = clock.instant();
        ProtocolTaskRunEntry recorded = null;
        boolean liveRun = false;

        for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
            Optional<ProtocolTaskRunEntry> raw = store.load(taskKey);
            Optional<ProtocolTaskRunEntry> current = raw.filter(entry -> !entry.isExpired(now));
            if (current.isEmpty()) {
                // Nobody holds the task yet (or the previous row expired): keep the request for
                // whoever acquires it next. The expired row is the expected value for the CAS.
                ProtocolTaskRunEntry intent =
                        ProtocolTaskRunEntry.intentOnly(now.plus(intentTtl), now);
                if (store.compareAndSet(taskKey, raw.orElse(null), intent)) {
                    recorded = intent;
                    break;
                }
                continue;
            }
            ProtocolTaskRunEntry entry = current.get();
            if (entry.cancelRequested()) {
                // Already recorded (a repeated cancel): reuse it instead of writing again.
                recorded = entry;
                liveRun = entry.isLiveLease(now);
                break;
            }
            liveRun = entry.isLiveLease(now);
            ProtocolTaskRunEntry next = entry.withCancelRequested(now);
            if (store.compareAndSet(taskKey, entry, next)) {
                recorded = next;
                break;
            }
        }

        if (recorded == null) {
            // Nothing was persisted, so nothing can be delivered either: reporting success would
            // tell the caller a stop happened that will never be observed.
            log.warn(
                    "Failed to record cancel intent for {} after {} attempts",
                    taskKey,
                    MAX_CAS_ATTEMPTS);
            return CancelRequestResult.NOT_RECORDED;
        }

        Runnable handler = cancelHandlers.get(taskKey);
        if (handler != null) {
            // Local delivery is synchronous so the owner interrupts without waiting for its poll.
            handler.run();
        }
        if (recorded.hasLease() && !ownerId().equals(recorded.ownerId())) {
            store.notifyOwner(taskKey, recorded);
        }
        return liveRun || handler != null
                ? CancelRequestResult.SIGNALLED
                : CancelRequestResult.NO_LIVE_RUN;
    }

    @Override
    public boolean isCancelled(String taskKey) {
        if (taskKey == null) {
            return false;
        }
        return read(taskKey, clock.instant())
                .map(ProtocolTaskRunEntry::cancelRequested)
                .orElse(false);
    }

    @Override
    public void delete(String taskKey) {
        if (taskKey == null) {
            return;
        }
        for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
            // Raw, not live-filtered: an expired row still occupies the key and must be removed.
            Optional<ProtocolTaskRunEntry> current = store.load(taskKey);
            if (current.isEmpty()) {
                return;
            }
            if (store.compareAndSet(taskKey, current.get(), null)) {
                return;
            }
        }
        log.warn(
                "Giving up deleting run entry for {} after {} attempts", taskKey, MAX_CAS_ATTEMPTS);
    }

    /** Reads the entry, treating an expired one as absent without deleting it. */
    private Optional<ProtocolTaskRunEntry> read(String taskKey, Instant now) {
        return store.load(taskKey).filter(entry -> !entry.isExpired(now));
    }

    private static Duration positiveOr(Duration leaseTtl) {
        return leaseTtl == null || leaseTtl.isZero() || leaseTtl.isNegative()
                ? DEFAULT_LEASE_TTL
                : leaseTtl;
    }
}
