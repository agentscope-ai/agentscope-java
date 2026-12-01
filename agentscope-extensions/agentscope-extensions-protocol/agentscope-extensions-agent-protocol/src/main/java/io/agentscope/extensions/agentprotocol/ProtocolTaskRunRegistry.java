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

import java.time.Duration;
import java.util.Optional;

/**
 * Execution-plane coordination for Agent Protocol tasks: who is running a task right now, and has
 * anyone asked for it to stop.
 *
 * <p>This is the shared-state counterpart of the in-process executor. It answers the three questions
 * the task store cannot answer from a single JVM:
 *
 * <ul>
 *   <li><strong>Ownership</strong> — {@link #tryAcquire} is a lease, so exactly one instance starts a
 *       run for a given {@code task_id}. This replaces an in-process "is a future still running?"
 *       check, which silently allowed a second instance to start the same task.
 *   <li><strong>Cancellation</strong> — {@link #requestCancel} records the intent for the whole
 *       cluster and delivers it to the owner, which stops cooperatively. A local-only interrupt
 *       cancels nothing when the run lives on another instance.
 *   <li><strong>Liveness</strong> — {@link #find} exposes the current lease, so a caller can tell a
 *       live run from one whose owner died. Whether an expired lease is retried, failed, or left
 *       alone is an application decision; this interface only reports the facts.
 * </ul>
 *
 * <p>The framework ships {@link InMemoryProtocolTaskRunRegistry} as a process-local default and
 * {@link AbstractProtocolTaskRunRegistry} as the distributed extension point. A multi-instance
 * deployment implements {@link ProtocolTaskRunStore} — a CAS key/value primitive — and extends the
 * base class, which supplies every rule below. That split is deliberate: Redis {@code SET task:{id}
 * <ownerId:leaseId> NX PX <ttl>} with a compare-and-extend script, etcd leases, and a database row
 * with optimistic locking are all viable, and none of them should be re-implemented as protocol
 * logic. Shipping a ready-made shared implementation is still avoided, because a lease must expire
 * and the framework's {@code BaseStore} abstraction has no TTL — a BaseStore-backed table would keep
 * one row per task id forever.
 *
 * <p>An implementation written directly against this interface must:
 *
 * <ul>
 *   <li>make {@link #tryAcquire} atomic across instances;
 *   <li><strong>keep the cancel intent when no lease exists</strong> — a cancel that arrives before
 *       the task is acquired is otherwise lost without an error, which is the failure mode that
 *       looks like "stop sometimes does nothing" in production;
 *   <li>keep {@link #bindCancelHandler} process-local and use it to deliver a {@link #requestCancel}
 *       that arrives on a different instance;
 *   <li>clear any cancel intent when the owning lease is released.
 * </ul>
 *
 * <p>{@link AbstractProtocolTaskRunRegistry} satisfies all four; prefer it over starting from this
 * interface unless the storage cannot express compare-and-set.
 *
 * <p><strong>Why the parent side has a second, similar-looking mechanism.</strong> The harness keeps
 * its own {@code CancelIntentStore} for the same reason this interface exists — a shared place to
 * record "someone asked for a stop" — and the two are deliberately not merged. This registry owns
 * <em>task runs</em>: keyed by {@code task_id}, read by the child-side executor, carrying a lease
 * that must survive across processes. The parent-side store owns <em>turns</em>: keyed by session,
 * read by the parent's own loop, and finished when the turn finishes. One session has at most one
 * turn but many tasks, and a task outlives any single turn, so a merged type would need two keys and
 * two lifetimes — the abstraction that fits neither. They meet at one point only: a stopped turn
 * asks {@code requestCancel} for each task it spawned.
 */
public interface ProtocolTaskRunRegistry {

    /** Outcome of persisting and delivering a cancellation intent. */
    enum CancelRequestResult {
        /** A live run or local cancel handler was found and signalled. */
        SIGNALLED,
        /** The intent was persisted, but no live run was present to receive it yet. */
        NO_LIVE_RUN,
        /** The cancellation intent could not be persisted. */
        NOT_RECORDED
    }

    /**
     * Whether lease state is visible to other processes.
     *
     * <p>The default is a process-local implementation. A distributed protocol configuration
     * requires every state collaborator to report {@code true}; a partial configuration is logged
     * as a warning by {@link AgentProtocolTaskStore}, not rejected — the framework cannot count
     * instances, so refusing the mix would break a valid single-process deployment.
     */
    default boolean isDistributed() {
        return false;
    }

    /**
     * Claims execution ownership of {@code taskId} for {@code leaseTtl}, or returns empty when a
     * live lease is already held — by this or any other instance.
     *
     * <p>The caller is expected to release the lease when the run finishes, and to pause-hold it
     * across an {@code awaiting_confirm} window only by releasing it: a paused task has no owner, so
     * that any instance can serve the following {@code /resume}.
     */
    Optional<ProtocolTaskLease> tryAcquire(String taskId, Duration leaseTtl);

    /**
     * Extends the lease to {@code now + leaseTtl}; {@code false} when it is no longer held.
     *
     * <p>{@code false} is not advisory. It means ownership has moved — the lease expired and another
     * instance may already be running the task — so the caller must stop its own run instead of
     * finishing it as a second owner. Implementations must therefore keep answering {@code false}
     * for a lease they no longer hold rather than extending it best-effort.
     */
    boolean renew(ProtocolTaskLease lease, Duration leaseTtl);

    /** Gives up the lease. Idempotent: a lease already expired or taken over stays untouched. */
    void release(ProtocolTaskLease lease);

    /** Returns the live lease for {@code taskId}, or empty when nobody owns it. */
    Optional<ProtocolTaskLease> find(String taskId);

    /**
     * Registers the handler that stops the run of {@code taskId} on <em>this</em> instance. It is
     * invoked by {@link #requestCancel} when the intent reaches the owner.
     */
    void bindCancelHandler(String taskId, Runnable handler);

    /** Removes the handler registered by {@link #bindCancelHandler}. Idempotent. */
    void unbindCancelHandler(String taskId);

    /**
     * Records a cancellation intent for the cluster and delivers it to the owning instance.
     *
     * <p>The intent must be persisted <em>before</em> delivery is attempted, and it must be
     * persisted even when no lease is held: a cancel can legitimately arrive before the task is
     * acquired, and dropping it there loses the request with no error anywhere. An implementation
     * that only writes to a live lease entry passes every single-instance test and fails silently
     * in production.
     *
     * @return the persisted/delivery outcome; {@link CancelRequestResult#NOT_RECORDED} means the
     *     request must not be reported as accepted
     */
    CancelRequestResult requestCancel(String taskId);

    /**
     * Whether cancellation has been requested for {@code taskId}; polled by the run itself.
     *
     * <p>This is a fast path, not the authority. The intent lives in the lease entry, and a takeover
     * rewrites that entry without carrying the intent forward — so {@code false} does not prove the
     * task was never cancelled. The record is the authority: a run whose {@code RUNNING} write is
     * rejected knows another writer settled the task, which is why the store checks that write result
     * instead of relying on this flag alone. Read this method as "is there a signal right now", not
     * as "is the task cancelled".
     */
    boolean isCancelled(String taskId);

    /**
     * Deletes the lease entry and any cancel intent for {@code taskId}.
     *
     * <p>Archival entry point for a task that is already terminal. <b>Do not call it while a run
     * still owns the task</b>: dropping the lease lets another instance acquire it immediately, so
     * two runs would execute the same task.
     *
     * <p>The default throws, so an implementation opts in explicitly.
     */
    default void delete(String taskId) {
        throw new UnsupportedOperationException(getClass().getName() + " cannot delete leases");
    }
}
