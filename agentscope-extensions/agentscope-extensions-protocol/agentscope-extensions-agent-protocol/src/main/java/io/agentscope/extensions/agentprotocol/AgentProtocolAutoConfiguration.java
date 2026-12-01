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

import io.agentscope.harness.agent.HarnessAgent;
import java.nio.file.Path;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * Registers task protocol REST endpoints when enabled.
 *
 * <p>{@link ConditionalOnBean} is applied at the {@code @Bean} method level (not class level) to
 * avoid Spring Boot auto-configuration ordering issues: class-level {@code @ConditionalOnBean} on
 * {@code @AutoConfiguration} classes may evaluate before user-defined beans are registered.
 *
 * <p>Agent selection goes through {@link AgentFactory}. Without a user-defined bean, the default
 * factory resolves the single {@link HarnessAgent} bean for every task; define an
 * {@link AgentFactory} bean to route per {@code agent_id} or submission context.
 *
 * <p>Protocol task metadata is persisted through {@link ProtocolTaskRepository},
 * rooted at {@link AgentProtocolProperties#getTaskStorePath()} by default — not through any
 * execution agent's workspace.
 *
 * <p>All {@link RuntimeContextCustomizer} beans are applied, in {@code @Order}, to the runtime
 * context of every task run.
 *
 * <p>{@link ProtocolTaskRunRegistry} and {@link AgentProtocolEventBus} default to process-local
 * implementations. Neither is part of {@link ProtocolStores} — a lease must expire and a bus is a
 * per-task stream, while {@code BaseStore} has no TTL — so a deployment where {@code /tasks},
 * {@code /resume}, {@code /cancel} and the {@code /wait} poll can reach different instances declares
 * its own bean of each type over the infrastructure that fits (Redis TTLs, etcd leases, a pub/sub
 * topic). Declaring the bean is the only entry point for those two: this class yields to it, and
 * nothing else carries a second copy that could be configured inconsistently. Disagreement between
 * shared and local collaborators is logged at startup rather than rejected, because nothing can
 * count instances.
 *
 * <p>For concurrent task execution, register the {@link HarnessAgent} bean as
 * {@code @Scope("prototype")} so that each task obtains its own instance. Alternatively, configure
 * the singleton with {@code checkRunning(false)} if concurrent access is otherwise safe.
 */
@AutoConfiguration
@EnableConfigurationProperties(AgentProtocolProperties.class)
@ConditionalOnProperty(prefix = "agentscope.agent-protocol", name = "enabled", havingValue = "true")
public class AgentProtocolAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(AgentProtocolEventBus.class)
    public AgentProtocolEventBus agentProtocolEventBus(AgentProtocolProperties properties) {
        return new AgentProtocolTaskEventBus(properties.getSseReplayBufferSize());
    }

    @Bean
    @ConditionalOnBean(HarnessAgent.class)
    @ConditionalOnMissingBean(AgentFactory.class)
    public AgentFactory agentProtocolAgentFactory(ObjectProvider<HarnessAgent> agentProvider) {
        return request -> agentProvider.getObject();
    }

    @Bean
    @ConditionalOnMissingBean(ProtocolTaskRepository.class)
    public ProtocolTaskRepository agentProtocolTaskRepository(
            AgentProtocolProperties properties, ObjectProvider<ProtocolStores> sharedStores) {
        ProtocolStores shared = sharedStores(sharedStores);
        return shared != null
                ? shared.taskRepository()
                : new WorkspaceProtocolTaskRepository(Path.of(properties.getTaskStorePath()));
    }

    /**
     * Execution ownership and cancellation.
     *
     * <p>Process-local by default. A deployment that runs several instances provides its own {@link
     * ProtocolTaskRunRegistry} bean, and that bean replaces this one — {@link ProtocolStores} does
     * not carry a second entry point.
     *
     * <p>The shortest correct path is to implement {@link ProtocolTaskRunStore} (a CAS key/value
     * primitive over Redis, etcd, or a table with optimistic locking) and extend {@link
     * AbstractProtocolTaskRunRegistry}, which supplies lease fencing, intent persistence, and the
     * takeover rules. Writing a registry directly against the interface is possible but shifts four
     * non-obvious invariants — atomic acquisition, intent-before-lease, process-local handlers,
     * intent cleanup on release — onto the deployment. The framework ships no ready-made shared
     * implementation because a lease has to expire and {@link
     * io.agentscope.harness.agent.filesystem.remote.store.BaseStore} has no TTL.
     *
     * <p>The task store logs the shared/local split at startup when the default is kept, so "records
     * are shared but leases are not" is visible rather than silently wrong.
     */
    @Bean
    @ConditionalOnMissingBean(ProtocolTaskRunRegistry.class)
    public ProtocolTaskRunRegistry agentProtocolRunRegistry() {
        return InMemoryProtocolTaskRunRegistry.inMemory();
    }

    /**
     * Submission metadata re-read by {@code /resume}. A {@link ProtocolStores} bean switches it to a
     * shared store; without one the records stay in process.
     */
    @Bean
    @ConditionalOnMissingBean(ProtocolTaskContextStore.class)
    public ProtocolTaskContextStore agentProtocolContextStore(
            ObjectProvider<ProtocolStores> sharedStores) {
        ProtocolStores shared = sharedStores(sharedStores);
        return shared != null
                ? shared.contextStore()
                : BaseStoreProtocolTaskContextStore.inMemory();
    }

    /**
     * Ownership record for client-named sessions. A {@link ProtocolStores} bean switches it to a
     * shared store, which is what a deployment where a follow-up can land on another instance
     * needs.
     */
    @Bean
    @ConditionalOnMissingBean(ProtocolSessionRegistry.class)
    public ProtocolSessionRegistry agentProtocolSessionRegistry(
            ObjectProvider<ProtocolStores> sharedStores) {
        ProtocolStores shared = sharedStores(sharedStores);
        return shared != null
                ? shared.sessionRegistry()
                : BaseStoreProtocolSessionRegistry.inMemory();
    }

    /**
     * The task state machine.
     *
     * <p>Steps aside when the deployment declares its own, so turning {@code enabled} on in an
     * application that hand-wires a store does not produce two stores (and two controllers, which
     * would fail at startup with an ambiguous mapping). A hand-wired store keeps whatever
     * collaborators it was built with; the sweeper below still attaches to it.
     */
    @Bean
    @ConditionalOnBean({AgentFactory.class, ProtocolTaskRepository.class})
    @ConditionalOnMissingBean(AgentProtocolTaskStore.class)
    public AgentProtocolTaskStore agentProtocolTaskStore(
            AgentFactory agentFactory,
            ProtocolTaskRepository taskRepository,
            AgentProtocolEventBus eventBus,
            ProtocolTaskRunRegistry runRegistry,
            ProtocolTaskContextStore contextStore,
            ProtocolSessionRegistry sessionRegistry,
            AgentProtocolProperties properties,
            ObjectProvider<RuntimeContextCustomizer> runtimeContextCustomizers) {
        return new AgentProtocolTaskStore(
                agentFactory,
                taskRepository,
                eventBus,
                properties,
                runtimeContextCustomizers.orderedStream().toList(),
                runRegistry,
                contextStore,
                sessionRegistry);
    }

    @Bean
    @ConditionalOnBean(AgentProtocolTaskStore.class)
    @ConditionalOnMissingBean(AgentProtocolController.class)
    public AgentProtocolController agentProtocolController(
            AgentProtocolTaskStore store, AgentProtocolProperties properties) {
        return new AgentProtocolController(store, properties);
    }

    /**
     * The optional convergence timer.
     *
     * <p>Always registered so a deployment can turn it on with one property rather than a bean; with
     * {@code sweep-interval-ms=0} (the default) it starts no thread. It attaches to whichever
     * {@link AgentProtocolTaskStore} is in the context, including a hand-wired one, and yields to a
     * user-declared sweeper of its own.
     */
    @Bean
    @ConditionalOnBean(AgentProtocolTaskStore.class)
    @ConditionalOnMissingBean(AgentProtocolSweeper.class)
    public AgentProtocolSweeper agentProtocolSweeper(
            AgentProtocolTaskStore store, AgentProtocolProperties properties) {
        return new AgentProtocolSweeper(store, properties);
    }

    /**
     * The user's {@link ProtocolStores} bean, if any.
     *
     * <p>One lookup for all three state collaborators so they cannot be read from different sources:
     * the whole point of the bean is that its collaborators agree with each other.
     */
    private static ProtocolStores sharedStores(ObjectProvider<ProtocolStores> provider) {
        return provider.getIfAvailable();
    }
}
