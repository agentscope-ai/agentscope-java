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

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Process-local run registry: the default, and the only implementation the framework ships.
 *
 * <p>Leases live in a {@link ConcurrentHashMap} and are fenced by the map's own atomic
 * {@code compute}, which is enough for one process and nothing more. A deployment that runs several
 * instances must supply its own {@link ProtocolTaskRunRegistry} backed by infrastructure with
 * leases: Redis {@code SET NX PX} plus a compare-and-extend Lua script, etcd leases, or a database
 * row with an expiry and a sweeper. The framework deliberately does not ship such an implementation
 * — see the interface javadoc for why.
 *
 * <p>Expiry is logical, not physical: an entry stays in the map after its deadline (so a taken-over
 * task's cancel intent is still readable) and is replaced or dropped the next time it is written.
 * Entries for task ids that never come back therefore accumulate for the lifetime of the process.
 * That is bounded by the number of distinct tasks this instance served, and it disappears with the
 * process — which is exactly the property a shared implementation cannot rely on, and why this one
 * is not a distributed substitute.
 */
public final class InMemoryProtocolTaskRunRegistry implements ProtocolTaskRunRegistry {

    private static final Duration DEFAULT_LEASE_TTL = Duration.ofMinutes(1);
    private static final Duration DEFAULT_INTENT_TTL = Duration.ofMinutes(5);

    private final Map<String, Entry> leases = new ConcurrentHashMap<>();
    private final Map<String, Runnable> cancelHandlers = new ConcurrentHashMap<>();
    private final String ownerId;
    private final Clock clock;

    /** Creates a registry that identifies this JVM in every lease it holds. */
    public InMemoryProtocolTaskRunRegistry() {
        this(defaultOwnerId(), Clock.systemUTC());
    }

    InMemoryProtocolTaskRunRegistry(String ownerId, Clock clock) {
        this.ownerId = Objects.requireNonNull(ownerId, "ownerId");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** The process-local default; equivalent to {@code new InMemoryProtocolTaskRunRegistry()}. */
    public static InMemoryProtocolTaskRunRegistry inMemory() {
        return new InMemoryProtocolTaskRunRegistry();
    }

    /** Identifier this registry reports as lease owner: {@code <host>:<pid>:<random>}. */
    public String ownerId() {
        return ownerId;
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
        AtomicReference<Entry> acquired = new AtomicReference<>();
        leases.compute(
                taskId,
                (key, current) -> {
                    if (current != null
                            && !current.intentOnly
                            && current.lease.expiresAt().isAfter(now)) {
                        return current;
                    }
                    boolean keepIntent =
                            current != null
                                    && current.intentOnly
                                    && current.cancelRequested
                                    && current.lease.expiresAt().isAfter(now);
                    Entry fresh = new Entry(candidate, keepIntent, false);
                    acquired.set(fresh);
                    return fresh;
                });
        return Optional.ofNullable(acquired.get()).map(Entry::lease);
    }

    @Override
    public boolean renew(ProtocolTaskLease lease, Duration leaseTtl) {
        if (lease == null) {
            return false;
        }
        AtomicBoolean renewed = new AtomicBoolean();
        leases.computeIfPresent(
                lease.taskId(),
                (key, current) -> {
                    if (!current.lease.leaseId().equals(lease.leaseId())) {
                        return current;
                    }
                    renewed.set(true);
                    return new Entry(
                            new ProtocolTaskLease(
                                    key,
                                    current.lease.ownerId(),
                                    lease.leaseId(),
                                    clock.instant().plus(positiveOr(leaseTtl))),
                            current.cancelRequested,
                            false);
                });
        return renewed.get();
    }

    @Override
    public void release(ProtocolTaskLease lease) {
        if (lease == null) {
            return;
        }
        leases.computeIfPresent(
                lease.taskId(),
                (key, current) -> {
                    if (!current.lease.leaseId().equals(lease.leaseId())) {
                        return current;
                    }
                    if (!current.lease.expiresAt().isAfter(clock.instant())) {
                        // Already expired: another instance may be starting, so dropping the entry
                        // here could erase a newer acquisition. Leave it to be overwritten.
                        return current;
                    }
                    return null;
                });
    }

    @Override
    public Optional<ProtocolTaskLease> find(String taskId) {
        if (taskId == null) {
            return Optional.empty();
        }
        Entry entry = leases.get(taskId);
        if (entry == null
                || entry.intentOnly
                || !entry.lease.expiresAt().isAfter(clock.instant())) {
            return Optional.empty();
        }
        return Optional.of(entry.lease);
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
        AtomicBoolean liveRun = new AtomicBoolean();
        leases.compute(
                taskId,
                (key, current) -> {
                    Instant now = clock.instant();
                    if (current == null
                            || (!current.intentOnly && !current.lease.expiresAt().isAfter(now))) {
                        ProtocolTaskLease intentLease =
                                new ProtocolTaskLease(
                                        taskId,
                                        ownerId,
                                        "intent-" + UUID.randomUUID(),
                                        now.plus(DEFAULT_INTENT_TTL));
                        liveRun.set(false);
                        return new Entry(intentLease, true, true);
                    }
                    liveRun.set(!current.intentOnly);
                    return current.cancelRequested
                            ? current
                            : new Entry(current.lease, true, current.intentOnly);
                });
        if (handler != null) {
            handler.run();
        }
        return liveRun.get() || handler != null
                ? CancelRequestResult.SIGNALLED
                : CancelRequestResult.NO_LIVE_RUN;
    }

    @Override
    public boolean isCancelled(String taskId) {
        if (taskId == null) {
            return false;
        }
        Entry entry = leases.get(taskId);
        if (entry == null || !entry.lease.expiresAt().isAfter(clock.instant())) {
            if (entry != null) {
                leases.remove(taskId, entry);
            }
            return false;
        }
        return entry.cancelRequested;
    }

    @Override
    public void delete(String taskId) {
        if (taskId == null) {
            return;
        }
        leases.remove(taskId);
    }

    private static Duration positiveOr(Duration leaseTtl) {
        return leaseTtl == null || leaseTtl.isZero() || leaseTtl.isNegative()
                ? DEFAULT_LEASE_TTL
                : leaseTtl;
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

    private record Entry(ProtocolTaskLease lease, boolean cancelRequested, boolean intentOnly) {}
}
