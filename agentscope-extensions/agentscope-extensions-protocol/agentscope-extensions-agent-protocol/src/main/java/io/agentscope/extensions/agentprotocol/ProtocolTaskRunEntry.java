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

import java.time.Instant;
import java.util.Objects;

/**
 * One persisted row of run state: the lease on a task, the cluster-wide cancel intent for it, or
 * both.
 *
 * <p>An entry exists in three shapes, and the distinction is the whole point of this type:
 *
 * <ul>
 *   <li><strong>lease only</strong> — {@code ownerId} and {@code leaseId} set, {@code
 *       cancelRequested} false: somebody is running the task.
 *   <li><strong>lease with intent</strong> — the same, plus {@code cancelRequested} true: a cancel
 *       arrived for a run that exists, so the owner stops when it polls.
 *   <li><strong>intent only</strong> — {@code ownerId} and {@code leaseId} null: a cancel arrived
 *       before anybody acquired the task. Keeping this row is what makes "cancel a task that has
 *       not started yet" work across instances; dropping it silently loses the request.
 * </ul>
 *
 * <p>{@code expiresAt} is the lease deadline for the first two shapes and the intent deadline for
 * the third. Both are supplied by the registry, because a shared backend without native TTL needs a
 * logical expiry to read the row as absent.
 *
 * @param ownerId instance holding the lease, or {@code null} for an intent-only entry
 * @param leaseId acquisition identifier, or {@code null} for an intent-only entry
 * @param expiresAt lease expiry, or intent expiry for an intent-only entry
 * @param cancelRequested whether a cancel intent is recorded
 * @param cancelRequestedAt when the intent was first recorded, or {@code null} when none is
 * @see AbstractProtocolTaskRunRegistry
 */
public record ProtocolTaskRunEntry(
        String ownerId,
        String leaseId,
        Instant expiresAt,
        boolean cancelRequested,
        Instant cancelRequestedAt) {

    /**
     * @throws IllegalArgumentException when {@code expiresAt} is null, or when exactly one of
     *     {@code ownerId} / {@code leaseId} is set — a half lease cannot be fenced and must not be
     *     stored
     */
    public ProtocolTaskRunEntry {
        Objects.requireNonNull(expiresAt, "expiresAt");
        if ((ownerId == null) != (leaseId == null)) {
            throw new IllegalArgumentException(
                    "ownerId and leaseId must both be set or both be null");
        }
    }

    /** An intent-only entry: the cancel arrived before any acquisition. */
    public static ProtocolTaskRunEntry intentOnly(Instant expiresAt, Instant requestedAt) {
        return new ProtocolTaskRunEntry(null, null, expiresAt, true, requestedAt);
    }

    /** Whether this entry describes a lease somebody could still be holding. */
    public boolean hasLease() {
        return ownerId != null && leaseId != null;
    }

    /** Whether the entry is past its deadline at {@code now} and must read as absent. */
    public boolean isExpired(Instant now) {
        return !expiresAt.isAfter(now);
    }

    /** A live lease that expires after {@code now}. */
    public boolean isLiveLease(Instant now) {
        return hasLease() && !isExpired(now);
    }

    /** The same entry with the cancel intent raised; the original request time is kept. */
    public ProtocolTaskRunEntry withCancelRequested(Instant at) {
        if (cancelRequested) {
            return this;
        }
        return new ProtocolTaskRunEntry(ownerId, leaseId, expiresAt, true, at);
    }

    /** The same entry re-leased to {@code ownerId}/{@code leaseId}, carrying the intent forward. */
    public ProtocolTaskRunEntry withLease(
            String ownerId, String leaseId, Instant expiresAt, boolean keepIntent) {
        return new ProtocolTaskRunEntry(
                ownerId,
                leaseId,
                expiresAt,
                keepIntent && cancelRequested,
                keepIntent ? cancelRequestedAt : null);
    }

    /** The same lease extended to {@code expiresAt}. */
    public ProtocolTaskRunEntry withExpiry(Instant expiresAt) {
        return new ProtocolTaskRunEntry(
                ownerId, leaseId, expiresAt, cancelRequested, cancelRequestedAt);
    }
}
