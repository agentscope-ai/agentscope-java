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

import java.util.Optional;

/**
 * The only thing a distributed deployment must implement: a small compare-and-set key/value store.
 *
 * <p>Everything that is easy to get wrong — fencing a lease by {@code leaseId}, keeping a cancel
 * intent when no lease exists, not erasing a newer acquisition while releasing an older one — lives
 * in {@link AbstractProtocolTaskRunRegistry}. This interface is just the primitive it needs, so a
 * Redis or database adapter is a few dozen lines rather than a re-implementation of the protocol.
 *
 * <p><strong>Contract.</strong> {@link #compareAndSet} must be atomic across every instance sharing
 * the store. A best-effort {@code put} is not a substitute: two instances could both observe "no
 * lease" and both start the same task, which is the failure this whole collaborator exists to
 * prevent. If the backend cannot provide atomicity, wrap it in a lock or use a different backend.
 *
 * <p><strong>Encoding.</strong> Keys are opaque strings produced by the registry; do not parse
 * them. Values are {@link ProtocolTaskRunEntry}, which maps naturally onto a row or a hash. Redis
 * adapters usually store {@code ownerId:leaseId} plus flags in a hash and rely on {@code PEXPIRE}
 * for {@code expiresAt}; relational adapters store the columns as they are and let {@code
 * expiresAt} do the expiry check.
 *
 * @see AbstractProtocolTaskRunRegistry
 */
public interface ProtocolTaskRunStore {

    /**
     * Reads the entry for {@code key}.
     *
     * @return the entry, or empty when the key is absent or already expired in the backend
     */
    Optional<ProtocolTaskRunEntry> load(String key);

    /**
     * Replaces the entry for {@code key} only if it still equals {@code expected}.
     *
     * <p>{@code expected == null} means "only if the key does not exist", which is how a lease is
     * acquired and how an intent-only entry is created.
     *
     * @return {@code true} when the write happened; {@code false} when the current value differed,
     *     in which case the caller must re-read and retry
     */
    boolean compareAndSet(String key, ProtocolTaskRunEntry expected, ProtocolTaskRunEntry next);

    /**
     * Best-effort low-latency wake-up for the instance that currently owns {@code key}.
     *
     * <p>Implementations may publish on a channel, push to a local queue, or do nothing. Doing
     * nothing is safe but slow: the owner still notices through {@link
     * ProtocolTaskRunRegistry#isCancelled} polling, which the run performs every {@code
     * cancelCheckIntervalMs} (500 ms by default). That polling is the guarantee; this call only
     * removes the wait.
     *
     * @param key lease key the intent was recorded for
     * @param current the entry after the intent was written, never {@code null}
     */
    default void notifyOwner(String key, ProtocolTaskRunEntry current) {
        // Polling covers it; implementations with pub/sub override this.
    }
}
