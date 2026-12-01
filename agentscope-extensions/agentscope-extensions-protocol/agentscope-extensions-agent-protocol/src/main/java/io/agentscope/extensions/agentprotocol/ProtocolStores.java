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

import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import java.util.Objects;

/**
 * One-line wiring for the three state collaborators that can share one {@link BaseStore}.
 *
 * <p>Its purpose is not to enable "distributed mode" — there is no such switch, and nothing at
 * runtime can tell how many processes read the store. Its purpose is to make the collaborators agree
 * by construction: they are built from the same store in one call, so a caller cannot end up with
 * shared task records next to process-local session records. Hand-assembling the beans is still
 * supported; the task store logs the shared/local split at startup so a mix is visible before
 * production.
 *
 * <p><b>Run leases and the event bus are deliberately not part of this class.</b> A lease has to be
 * reclaimed by expiry and a bus carries a per-task stream; neither is a key-value entry, and {@link
 * BaseStore} has no TTL. Both are replaced the ordinary way — declare a {@link
 * ProtocolTaskRunRegistry} or {@link AgentProtocolEventBus} bean over infrastructure that does fit
 * (Redis TTL keys, etcd leases, a database row with a sweeper, a pub/sub topic) and
 * auto-configuration yields to it. Keeping them out leaves one entry point per collaborator instead
 * of two with an order that callers would have to remember.
 *
 * <p>A deployment where several processes serve this protocol therefore declares three beans:
 *
 * <pre>{@code
 * @Bean
 * ProtocolStores protocolStores(BaseStore protocolStore) {
 *     return ProtocolStores.on(protocolStore);
 * }
 *
 * @Bean
 * ProtocolTaskRunRegistry runRegistry(UnifiedJedis jedis) {
 *     return new RedisRunRegistry(jedis);          // SET NX PX + compare-and-extend
 * }
 *
 * @Bean
 * AgentProtocolEventBus eventBus(UnifiedJedis jedis) {
 *     return new RedisStreamEventBus(jedis);       // cross-instance replay
 * }
 * }</pre>
 *
 * <p>Each collaborator keeps its own namespace under {@code agent-protocol}, so pointing several
 * implementations at one store never makes them share keys.
 *
 * <p>Pass the protocol control plane's own store instance. A store that is scoped by an agent
 * identifier — as a per-agent store usually is — partitions rows by whichever agent created the
 * instance; construct it with a dedicated identity (for example the protocol control-plane agent id)
 * so protocol state does not land under an execution agent's partition.
 *
 * <p>All three require atomic compare-and-set: task records use it for state transitions, session
 * ownership needs a check-then-act that cannot interleave, and both are written by several threads of
 * one process. {@link #on(BaseStore)} refuses a store without it
 * instead of wiring state that cannot be advanced safely. Note this is not a multi-instance
 * requirement — one process already writes these keys from several threads — so the check applies
 * to every deployment that uses this class. Object-storage implementations (OSS, COS) report no
 * atomic updates and cannot be used here; use Redis, JDBC, MySQL, PostgreSQL or MongoDB. A
 * deployment that wants the process-local defaults simply declares no bean at all.
 */
public final class ProtocolStores {

    private final AtomicProtocolTaskRepository taskRepository;
    private final ProtocolTaskContextStore contextStore;
    private final ProtocolSessionRegistry sessionRegistry;

    private ProtocolStores(
            AtomicProtocolTaskRepository taskRepository,
            ProtocolTaskContextStore contextStore,
            ProtocolSessionRegistry sessionRegistry) {
        this.taskRepository = taskRepository;
        this.contextStore = contextStore;
        this.sessionRegistry = sessionRegistry;
    }

    private static ProtocolStores fromStore(BaseStore store) {
        return new ProtocolStores(
                BaseStoreProtocolTaskRepository.shared(store),
                BaseStoreProtocolTaskContextStore.shared(store),
                BaseStoreProtocolSessionRegistry.shared(store));
    }

    /**
     * Wires the three state collaborators to {@code store}.
     *
     * @throws IllegalStateException when {@code store} cannot fence acquisitions with
     *     compare-and-set ({@link BaseStore#supportsAtomicJournalStorage()} is {@code false})
     */
    public static ProtocolStores on(BaseStore store) {
        Objects.requireNonNull(store, "store");
        if (!store.supportsAtomicJournalStorage()) {
            throw new IllegalStateException(
                    "ProtocolStores requires a BaseStore with atomic compare-and-set; "
                            + store.getClass().getName()
                            + " cannot fence the concurrent writers of one process (request"
                            + " threads, one run thread per task, the read-side repair), so records"
                            + " and session entries would overwrite each other. Use Redis, JDBC,"
                            + " MySQL, PostgreSQL or MongoDB, or omit this bean to keep the"
                            + " process-local defaults.");
        }
        return fromStore(store);
    }

    /** Task record persistence; the same instance on every call. */
    public AtomicProtocolTaskRepository taskRepository() {
        return taskRepository;
    }

    /** Submission metadata re-read by {@code /resume}; the same instance on every call. */
    public ProtocolTaskContextStore contextStore() {
        return contextStore;
    }

    /** Session ownership records; the same instance on every call. */
    public ProtocolSessionRegistry sessionRegistry() {
        return sessionRegistry;
    }
}
