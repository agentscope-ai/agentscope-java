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
package io.agentscope.extensions.agentprotocol;

import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Test-only {@link ProtocolTaskRunRegistry} over a shared {@link BaseStore}.
 *
 * <p>The framework deliberately does not ship a BaseStore-backed lease table: {@link BaseStore} has
 * no TTL, so released and abandoned entries stay forever, and a table that never shrinks is the
 * wrong default for a production registry. This class lives in the test tree because it is the only
 * way the cluster tests can make two registries share one store and exercise takeover, fencing and
 * cross-instance cancel delivery.
 *
 * <p>Layout: one entry per lease under {@code [agent-protocol, task-run-registry-leases]}, keyed by
 * the same opaque id the task store passes ({@code taskId}, or {@code session:<id>} for the
 * one-writer session guard), holding {@code state}, {@code owner_id}, {@code lease_id}, {@code
 * expires_at} and, when requested, {@code cancel_requested_at}. Keeping the cancel intent in the
 * lease record lets release clear both ownership and cancellation in one compare-and-set.
 *
 * <p>Leases carry their deadline in the value rather than relying on a store TTL, because {@link
 * BaseStore} has none. An expired entry is overwritten by the next acquisition and otherwise left
 * alone, which keeps the table proportional to the number of distinct task and session ids.
 *
 * <p>Correctness depends on compare-and-set. Construction rejects a store whose {@link
 * BaseStore#supportsAtomicJournalStorage()} is {@code false}, because a read-then-write fallback
 * cannot prevent two instances from acquiring in the same window.
 */
final class SharedTestRunRegistry implements ProtocolTaskRunRegistry {

    private static final List<String> LEASES =
            List.of("agent-protocol", "task-run-registry-leases");

    private static final String STATE = "state";
    private static final String ACTIVE = "active";
    private static final String INTENT = "intent";
    private static final String RELEASED = "released";
    private static final String OWNER_ID = "owner_id";
    private static final String LEASE_ID = "lease_id";
    private static final String EXPIRES_AT = "expires_at";
    private static final String CANCEL_REQUESTED_AT = "cancel_requested_at";

    private static final int MAX_CAS_ATTEMPTS = 5;
    private static final Duration DEFAULT_LEASE_TTL = Duration.ofMinutes(1);

    private final BaseStore store;
    private final String ownerId;
    private final Clock clock;
    private final boolean distributed;
    private final Map<String, Runnable> cancelHandlers = new ConcurrentHashMap<>();

    /** Creates a registry that identifies this JVM in every lease it holds. */
    SharedTestRunRegistry(BaseStore store) {
        this(store, defaultOwnerId(), Clock.systemUTC(), !(store instanceof InMemoryStore));
    }

    SharedTestRunRegistry(BaseStore store, String ownerId, Clock clock, boolean distributed) {
        this.store = requireAtomic(store);
        this.ownerId = Objects.requireNonNull(ownerId, "ownerId");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.distributed = distributed;
    }

    static SharedTestRunRegistry shared(BaseStore store) {
        return new SharedTestRunRegistry(store, defaultOwnerId(), Clock.systemUTC(), true);
    }

    @Override
    public boolean isDistributed() {
        return distributed;
    }

    /**
     * Identifier this registry reports as lease owner: {@code <host>:<pid>:<random>}.
     *
     * <p>Derived rather than configured, because instance identity is not a deployment decision:
     * every instance must report its own value. It is informative only — ownership is decided by the
     * per-acquisition lease id — but it is what lets a lease read from a shared store name the
     * instance holding it.
     */
    public String ownerId() {
        return ownerId;
    }

    private static String defaultOwnerId() {
        return hostName() + ":" + ProcessHandle.current().pid() + ":" + shortId();
    }

    private static String hostName() {
        String host = System.getenv("HOSTNAME");
        if (host == null || host.isBlank()) {
            host = System.getProperty("hostname");
        }
        if (host != null && !host.isBlank()) {
            return host;
        }
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            return "unknown-host";
        }
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    @Override
    public Optional<ProtocolTaskLease> tryAcquire(String taskId, Duration leaseTtl) {
        Objects.requireNonNull(taskId, "taskId");
        Instant now = clock.instant();
        ProtocolTaskLease candidate =
                new ProtocolTaskLease(
                        taskId,
                        ownerId,
                        UUID.randomUUID().toString(),
                        now.plus(positiveOr(leaseTtl)));
        if (!acquire(taskId, candidate, now)) {
            return Optional.empty();
        }
        return Optional.of(candidate);
    }

    private boolean acquire(String key, ProtocolTaskLease candidate, Instant now) {
        for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
            StoreItem current = store.get(LEASES, key);
            if (current == null) {
                if (store.putIfVersion(LEASES, key, encode(candidate), 0L)) {
                    return true;
                }
                continue;
            }
            Map<String, Object> candidateValue = encode(candidate);
            if (liveIntent(current.value(), now)) {
                candidateValue = withCancel(candidateValue);
            }
            ProtocolTaskLease held = decode(key, current.value());
            if (held != null && held.expiresAt().isAfter(now)) {
                return false;
            }
            if (store.putIfVersion(LEASES, key, candidateValue, current.version())) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean renew(ProtocolTaskLease lease, Duration leaseTtl) {
        if (lease == null) {
            return false;
        }
        Instant now = clock.instant();
        Instant expiresAt = now.plus(positiveOr(leaseTtl));
        StoreItem current = store.get(LEASES, lease.taskId());
        if (!heldBy(current, lease)) {
            return false;
        }
        for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
            StoreItem held = store.get(LEASES, lease.taskId());
            if (!heldBy(held, lease)) {
                return false;
            }
            if (store.putIfVersion(
                    LEASES, lease.taskId(), withExpiry(held.value(), expiresAt), held.version())) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void release(ProtocolTaskLease lease) {
        if (lease == null) {
            return;
        }
        for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
            StoreItem current = store.get(LEASES, lease.taskId());
            ProtocolTaskLease held =
                    decode(lease.taskId(), current == null ? null : current.value());
            if (!releasable(held, lease)) {
                return;
            }
            if (store.putIfVersion(
                    LEASES, lease.taskId(), encodeReleased(held), current.version())) {
                return;
            }
        }
    }

    private boolean releasable(ProtocolTaskLease held, ProtocolTaskLease lease) {
        return held != null
                && held.leaseId().equals(lease.leaseId())
                && held.expiresAt().isAfter(clock.instant());
    }

    @Override
    public Optional<ProtocolTaskLease> find(String taskId) {
        if (taskId == null) {
            return Optional.empty();
        }
        StoreItem item = store.get(LEASES, taskId);
        ProtocolTaskLease held = decode(taskId, item == null ? null : item.value());
        if (held == null || !held.expiresAt().isAfter(clock.instant())) {
            return Optional.empty();
        }
        return Optional.of(held);
    }

    @Override
    public void bindCancelHandler(String taskId, Runnable handler) {
        if (taskId == null || handler == null) {
            return;
        }
        cancelHandlers.put(taskId, handler);
    }

    @Override
    public void unbindCancelHandler(String taskId) {
        if (taskId != null) {
            cancelHandlers.remove(taskId);
        }
    }

    @Override
    public CancelRequestResult requestCancel(String taskId) {
        if (taskId == null) {
            return CancelRequestResult.NOT_RECORDED;
        }
        Runnable handler = cancelHandlers.get(taskId);
        boolean liveRun = find(taskId).isPresent();
        if (!recordCancel(taskId)) {
            return CancelRequestResult.NOT_RECORDED;
        }
        if (handler != null) {
            handler.run();
        }
        return liveRun || handler != null
                ? CancelRequestResult.SIGNALLED
                : CancelRequestResult.NO_LIVE_RUN;
    }

    @Override
    public boolean isCancelled(String taskId) {
        if (taskId == null) {
            return false;
        }
        StoreItem item = store.get(LEASES, taskId);
        return item != null
                && expiresAt(item.value()).isAfter(clock.instant())
                && cancelRequested(item.value());
    }

    @Override
    public void delete(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return;
        }
        store.delete(LEASES, taskId);
    }

    private boolean recordCancel(String taskId) {
        for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
            StoreItem current = store.get(LEASES, taskId);
            Map<String, Object> next;
            long expectedVersion = current == null ? 0L : current.version();
            if (current == null || decode(taskId, current.value()) == null) {
                next = intentOnly();
            } else {
                next = withCancel(current.value());
            }
            if (store.putIfVersion(LEASES, taskId, next, expectedVersion)) {
                return true;
            }
        }
        return false;
    }

    private static BaseStore requireAtomic(BaseStore store) {
        Objects.requireNonNull(store, "store");
        if (!store.supportsAtomicJournalStorage()) {
            throw new IllegalStateException(
                    "SharedTestRunRegistry requires atomic compare-and-set; "
                            + store.getClass().getName()
                            + " cannot fence concurrent lease acquisitions");
        }
        return store;
    }

    private static boolean heldBy(StoreItem item, ProtocolTaskLease lease) {
        if (item == null) {
            return false;
        }
        ProtocolTaskLease held = decode(lease.taskId(), item.value());
        return held != null && held.leaseId().equals(lease.leaseId());
    }

    private static Map<String, Object> encode(ProtocolTaskLease lease) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put(STATE, ACTIVE);
        value.put(OWNER_ID, lease.ownerId());
        value.put(LEASE_ID, lease.leaseId());
        value.put(EXPIRES_AT, lease.expiresAt().toEpochMilli());
        return value;
    }

    private static Map<String, Object> withExpiry(Map<String, Object> value, Instant expiresAt) {
        Map<String, Object> updated = new LinkedHashMap<>(value);
        updated.put(EXPIRES_AT, expiresAt.toEpochMilli());
        return updated;
    }

    private static Map<String, Object> encodeReleased(ProtocolTaskLease lease) {
        Map<String, Object> value = encode(lease);
        value.put(STATE, RELEASED);
        return value;
    }

    private Map<String, Object> withCancel(Map<String, Object> value) {
        Map<String, Object> updated = new LinkedHashMap<>(value);
        updated.putIfAbsent(CANCEL_REQUESTED_AT, clock.millis());
        return updated;
    }

    private Map<String, Object> intentOnly() {
        long now = clock.millis();
        Map<String, Object> value = new LinkedHashMap<>();
        value.put(STATE, INTENT);
        value.put(EXPIRES_AT, now + DEFAULT_LEASE_TTL.toMillis());
        value.put(CANCEL_REQUESTED_AT, now);
        return value;
    }

    private static boolean cancelRequested(Map<String, Object> value) {
        return value != null && value.get(CANCEL_REQUESTED_AT) instanceof Number;
    }

    private static boolean liveIntent(Map<String, Object> value, Instant now) {
        return value != null
                && INTENT.equals(value.get(STATE))
                && value.get(EXPIRES_AT) instanceof Number expiresAt
                && Instant.ofEpochMilli(expiresAt.longValue()).isAfter(now);
    }

    private static Instant expiresAt(Map<String, Object> value) {
        return value != null && value.get(EXPIRES_AT) instanceof Number expiresAt
                ? Instant.ofEpochMilli(expiresAt.longValue())
                : Instant.EPOCH;
    }

    private static ProtocolTaskLease decode(String key, Map<String, Object> value) {
        if (value == null) {
            return null;
        }
        if (!ACTIVE.equals(value.get(STATE))) {
            return null;
        }
        Object leaseId = value.get(LEASE_ID);
        Object expiresAt = value.get(EXPIRES_AT);
        if (leaseId == null || !(expiresAt instanceof Number deadline)) {
            return null;
        }
        Object owner = value.get(OWNER_ID);
        return new ProtocolTaskLease(
                key,
                owner == null ? "" : String.valueOf(owner),
                String.valueOf(leaseId),
                Instant.ofEpochMilli(deadline.longValue()));
    }

    private static Duration positiveOr(Duration leaseTtl) {
        if (leaseTtl == null || leaseTtl.isZero() || leaseTtl.isNegative()) {
            return DEFAULT_LEASE_TTL;
        }
        return leaseTtl;
    }
}
