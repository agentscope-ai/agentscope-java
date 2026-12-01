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
package io.agentscope.harness.agent.gateway;

import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Cluster-wide {@link SessionTurnGate} backed by {@link BaseStore}.
 *
 * <p>Answers the two questions a process-local gate cannot: is this session running
 * <em>somewhere</em>, and may this instance start a turn when another may already hold one. Both
 * matter for more than duplicate suppression — {@code CancelOutcome#CONFIDENCE_RUN_GONE} refuses to
 * report "stopped" unless {@link #isDistributed()} is {@code true}, so installing this gate is what
 * makes that answer available in a multi-instance deployment.
 *
 * <h2>How the lock works</h2>
 *
 * <p>The lease is a row holding {@code owner}, {@code leaseId}, {@code acquiredAt} and {@code
 * expiresAt}. Acquiring is a compare-and-set: create when absent, replace when the current row has
 * expired, and lose the race otherwise. The expiry is the only thing that makes a crashed instance
 * recoverable — there is no "unlock" request that a dead process could send.
 *
 * <p>Because the lease expires, it must be renewed while the turn is alive: a heartbeat rewrites
 * {@code expiresAt} every third of the TTL. Without it a turn longer than the TTL would look dead
 * and a second instance would start the same session. A renewal that finds the row gone or owned by
 * somebody else means the lease was stolen after a pause (GC, host freeze); it stops renewing and
 * logs, because there is nothing safe left to do.
 *
 * <h2>What this does not guarantee</h2>
 *
 * <p>The lease is advisory. A process that stalls longer than the TTL will have its lease taken
 * over and can then still be writing, so configure {@code ReActAgent} with {@code
 * conflictPolicy=FAIL} (as {@link SessionTurnGate} already recommends) to surface a concurrent
 * write instead of letting one overwrite the other. Release is best-effort: {@link BaseStore} has no
 * conditional delete, so the row is deleted only after re-reading it and confirming it is still ours.
 *
 * <p>Every method blocks on the store, so call it from a worker thread. {@code
 * HarnessGateway.withGatedTurn} already subscribes on {@code boundedElastic}, and {@code
 * isSessionRunning} is called from the wakeup dispatcher thread, so the in-tree call sites are fine.
 */
public final class StoreBackedSessionTurnGate implements SessionTurnGate, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(StoreBackedSessionTurnGate.class);

    /** Package-private so a test can plant an expired row without a real crash. */
    static final List<String> NAMESPACE = List.of("gateway", "turns");

    private static final String FIELD_OWNER = "owner";
    private static final String FIELD_LEASE_ID = "leaseId";
    private static final String FIELD_ACQUIRED_AT = "acquiredAt";
    private static final String FIELD_EXPIRES_AT = "expiresAt";

    /** Default lease lifetime; long enough to absorb one slow model call, short enough to recover. */
    public static final Duration DEFAULT_LEASE_TTL = Duration.ofSeconds(30);

    /**
     * Default time a waiting turn gives up after. The gateway propagates {@link TurnBusyException}
     * to the caller, so retries and backoff policy stay outside the gate.
     */
    public static final Duration DEFAULT_ACQUIRE_TIMEOUT = Duration.ofSeconds(10);

    private static final Duration DEFAULT_POLL_INTERVAL = Duration.ofMillis(50);
    private static final Duration MIN_POLL_INTERVAL = Duration.ofMillis(5);

    private final BaseStore store;
    private final String ownerId;
    private final Duration leaseTtl;
    private final Duration acquireTimeout;
    private final Duration pollInterval;
    private final Clock clock;
    private final ScheduledExecutorService suppliedHeartbeat;

    /** Created on first successful acquire: a gateway that never runs a turn needs no thread. */
    private volatile ScheduledExecutorService heartbeat;

    public StoreBackedSessionTurnGate(BaseStore store) {
        this(store, DEFAULT_LEASE_TTL, DEFAULT_ACQUIRE_TIMEOUT, DEFAULT_POLL_INTERVAL);
    }

    /**
     * @param store versioned key/value store shared by every instance
     * @param leaseTtl how long a lease stays valid without a heartbeat
     * @param acquireTimeout how long {@link #acquire(String)} waits before giving up
     * @param pollInterval how often a waiting acquirer re-reads the row
     */
    public StoreBackedSessionTurnGate(
            BaseStore store, Duration leaseTtl, Duration acquireTimeout, Duration pollInterval) {
        this(store, leaseTtl, acquireTimeout, pollInterval, Clock.systemUTC(), null);
    }

    StoreBackedSessionTurnGate(
            BaseStore store,
            Duration leaseTtl,
            Duration acquireTimeout,
            Duration pollInterval,
            Clock clock,
            ScheduledExecutorService heartbeat) {
        this.store = Objects.requireNonNull(store, "store");
        this.ownerId = UUID.randomUUID().toString();
        this.leaseTtl = positive(leaseTtl, "leaseTtl");
        this.acquireTimeout = positive(acquireTimeout, "acquireTimeout");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.suppliedHeartbeat = heartbeat;
        Duration poll = positive(pollInterval, "pollInterval");
        this.pollInterval = poll.compareTo(MIN_POLL_INTERVAL) < 0 ? MIN_POLL_INTERVAL : poll;
        if (!store.supportsAtomicJournalStorage()) {
            // Without compare-and-set two instances can both "win" the same key, which is a double
            // turn rather than a degraded lock. Refuse to start instead of failing silently later.
            throw new IllegalArgumentException(
                    "StoreBackedSessionTurnGate needs a store with compare-and-set support ("
                            + "supportsAtomicJournalStorage). "
                            + store.getClass().getName()
                            + " reports none, so two instances could run the same session"
                            + " concurrently.");
        }
    }

    @Override
    public TurnLease acquire(String key) throws InterruptedException, TurnBusyException {
        Objects.requireNonNull(key, "key");
        long deadline = System.nanoTime() + acquireTimeout.toNanos();
        while (true) {
            long now = clock.millis();
            StoreItem current = readRow(key);
            long expectedVersion = current == null ? 0L : current.version();
            boolean claimable = current == null || expiresAt(current) <= now;
            if (claimable) {
                String leaseId = UUID.randomUUID().toString();
                Map<String, Object> row = encode(leaseId, now, now + leaseTtl.toMillis());
                if (store.putIfVersion(NAMESPACE, keyOf(key), row, expectedVersion)) {
                    return new Lease(key, leaseId, now);
                }
                // Lost the race: another instance claimed it in the meantime. Fall through and
                // retry.
            }
            if (System.nanoTime() >= deadline) {
                throw new TurnBusyException(key);
            }
            Thread.sleep(Math.min(pollInterval.toMillis(), remainingMillis(deadline)));
        }
    }

    @Override
    public boolean isRunning(String key) {
        if (key == null) {
            return false;
        }
        StoreItem row = readRow(key);
        return row != null && expiresAt(row) > clock.millis();
    }

    /**
     * {@inheritDoc}
     *
     * <p>Always {@code true}: the row lives in the shared store, so another instance reads the same
     * answer. This is what lets a caller treat "not running" as evidence of a stop.
     */
    @Override
    public boolean isDistributed() {
        return true;
    }

    /** Stops the heartbeat thread. Leases already handed out still release on their own. */
    @Override
    public void close() {
        ScheduledExecutorService scheduler = this.heartbeat;
        if (scheduler != null && suppliedHeartbeat == null) {
            scheduler.shutdownNow();
        }
    }

    private StoreItem readRow(String key) {
        return store.get(NAMESPACE, keyOf(key));
    }

    /**
     * Encodes the gate key into a store key.
     *
     * <p>Gate keys are readable composites such as {@code web|r:room-1}; {@code extra} pairs make
     * them arbitrary in principle. Encoding keeps the key free of separators, so a backend that
     * renders keys as paths cannot split one lease into several, and matches what the cancel-intent
     * store does for the same gate key.
     */
    static String keyOf(String gateKey) {
        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(gateKey.getBytes(StandardCharsets.UTF_8));
    }

    private long remainingMillis(long deadlineNanos) {
        long remaining = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
        return Math.max(1L, remaining);
    }

    private ScheduledExecutorService heartbeat() {
        if (suppliedHeartbeat != null) {
            return suppliedHeartbeat;
        }
        ScheduledExecutorService existing = this.heartbeat;
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            if (this.heartbeat == null) {
                this.heartbeat =
                        Executors.newSingleThreadScheduledExecutor(
                                r -> {
                                    Thread t = new Thread(r, "agentscope-turn-gate-heartbeat");
                                    t.setDaemon(true);
                                    return t;
                                });
            }
            return this.heartbeat;
        }
    }

    /**
     * Rewrites {@code expiresAt} while the turn is alive.
     *
     * <p>A failed renewal is retried on the next tick rather than treated as fatal: transient store
     * errors are common and the lease is still valid until {@code expiresAt}. A renewal that finds
     * somebody else's {@code leaseId} is fatal and stops the heartbeat — the lease was taken over
     * after a pause, and pretending otherwise would only extend the overlap.
     */
    boolean renew(String key, String leaseId, long acquiredAt) {
        try {
            StoreItem current = readRow(key);
            if (current == null) {
                log.warn("Turn lease for {} disappeared; stopping renewal", key);
                return false;
            }
            long now = clock.millis();
            if (expiresAt(current) <= now) {
                log.warn("Turn lease for {} expired or was released; stopping renewal", key);
                return false;
            }
            if (!leaseId.equals(leaseId(current))) {
                log.warn(
                        "Turn lease for {} was taken over by another instance; stopping renewal. A"
                                + " stalled process longer than the lease TTL can overlap with its"
                                + " successor; use conflictPolicy=FAIL to surface it",
                        key);
                return false;
            }
            Map<String, Object> row = encode(leaseId, acquiredAt, now + leaseTtl.toMillis());
            if (!store.putIfVersion(NAMESPACE, keyOf(key), row, current.version())) {
                log.debug("Turn lease renewal for {} lost a version race; retrying next tick", key);
            }
            return true;
        } catch (RuntimeException e) {
            log.warn("Turn lease renewal for {} failed: {}", key, e.getMessage());
            return true;
        }
    }

    private Map<String, Object> encode(String leaseId, long acquiredAt, long expiresAt) {
        Map<String, Object> row = new HashMap<>();
        row.put(FIELD_OWNER, ownerId);
        row.put(FIELD_LEASE_ID, leaseId);
        row.put(FIELD_ACQUIRED_AT, acquiredAt);
        row.put(FIELD_EXPIRES_AT, expiresAt);
        return row;
    }

    private static String leaseId(StoreItem item) {
        Object value = item.value() == null ? null : item.value().get(FIELD_LEASE_ID);
        return value instanceof String id ? id : null;
    }

    private static long expiresAt(StoreItem item) {
        Object value = item.value() == null ? null : item.value().get(FIELD_EXPIRES_AT);
        return value instanceof Number n ? n.longValue() : 0L;
    }

    private static Duration positive(Duration value, String name) {
        if (value == null || value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }

    /** One acquired turn slot; renews itself until closed. */
    private final class Lease implements TurnLease {

        private final String key;
        private final String leaseId;
        private final long acquiredAt;
        private final AtomicBoolean released = new AtomicBoolean();
        private final AtomicBoolean renewalActive = new AtomicBoolean(true);
        private final AtomicReference<ScheduledFuture<?>> renewal = new AtomicReference<>();

        Lease(String key, String leaseId, long acquiredAt) {
            this.key = key;
            this.leaseId = leaseId;
            this.acquiredAt = acquiredAt;
            long interval = Math.max(1L, leaseTtl.toMillis() / 3);
            ScheduledFuture<?> scheduled =
                    heartbeat()
                            .scheduleWithFixedDelay(
                                    () -> {
                                        if (!renew(key, leaseId, acquiredAt)) {
                                            stopRenewal();
                                        }
                                    },
                                    interval,
                                    interval,
                                    TimeUnit.MILLISECONDS);
            renewal.set(scheduled);
            if (!renewalActive.get()) {
                scheduled.cancel(false);
            }
        }

        @Override
        public void close() {
            if (!released.compareAndSet(false, true)) {
                return;
            }
            stopRenewal();
            try {
                for (int attempt = 0; attempt < 3; attempt++) {
                    StoreItem current = readRow(key);
                    if (current == null || !leaseId.equals(leaseId(current))) {
                        // Another owner replaced the row after it expired. Leave that acquisition
                        // untouched; BaseStore has no conditional delete.
                        return;
                    }
                    if (store.putIfVersion(
                            NAMESPACE,
                            keyOf(key),
                            encode(leaseId, acquiredAt, 0L),
                            current.version())) {
                        return;
                    }
                }
                log.debug("Turn lease release for {} lost repeated version races", key);
            } catch (RuntimeException e) {
                log.warn("Failed to release turn lease for {}: {}", key, e.getMessage());
            }
        }

        private void stopRenewal() {
            if (!renewalActive.compareAndSet(true, false)) {
                return;
            }
            ScheduledFuture<?> scheduled = renewal.get();
            if (scheduled != null) {
                scheduled.cancel(false);
            }
        }
    }
}
