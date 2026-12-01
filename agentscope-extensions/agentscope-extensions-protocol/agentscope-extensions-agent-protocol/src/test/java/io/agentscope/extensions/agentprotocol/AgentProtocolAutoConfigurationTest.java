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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.subagent.protocol.RemoteAgentEvent;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import reactor.core.publisher.Flux;

class AgentProtocolAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner =
            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(AgentProtocolAutoConfiguration.class))
                    .withPropertyValues("agentscope.agent-protocol.enabled=true");

    @Test
    void createsInMemoryEventBusByDefault() {
        contextRunner.run(
                context ->
                        assertInstanceOf(
                                AgentProtocolTaskEventBus.class,
                                context.getBean(AgentProtocolEventBus.class)));
    }

    @Test
    void keepsUserEventBusWhenOneIsProvided() {
        AgentProtocolEventBus customEventBus = new TestEventBus();

        contextRunner
                .withBean(AgentProtocolEventBus.class, () -> customEventBus)
                .run(
                        context ->
                                assertSame(
                                        customEventBus,
                                        context.getBean(AgentProtocolEventBus.class)));
    }

    @Test
    void createsProcessLocalCollaboratorsByDefault() {
        contextRunner.run(
                context -> {
                    assertInstanceOf(
                            WorkspaceProtocolTaskRepository.class,
                            context.getBean(ProtocolTaskRepository.class));
                    assertInstanceOf(
                            InMemoryProtocolTaskRunRegistry.class,
                            context.getBean(ProtocolTaskRunRegistry.class));
                    assertInstanceOf(
                            BaseStoreProtocolTaskContextStore.class,
                            context.getBean(ProtocolTaskContextStore.class));
                });
    }

    @Test
    void protocolStoresBeanSwitchesCollaboratorsToTheSharedStore() {
        InMemoryStore shared = new InMemoryStore();
        ProtocolStores stores = ProtocolStores.on(shared);

        contextRunner
                .withBean(ProtocolStores.class, () -> stores)
                .run(
                        context -> {
                            assertSame(
                                    stores.taskRepository(),
                                    context.getBean(ProtocolTaskRepository.class));
                            // Leases are not part of ProtocolStores: a shared lease table needs a
                            // store with expiry, so the default stays process-local until the
                            // deployment supplies its own registry.
                            assertInstanceOf(
                                    InMemoryProtocolTaskRunRegistry.class,
                                    context.getBean(ProtocolTaskRunRegistry.class));
                            assertSame(
                                    stores.contextStore(),
                                    context.getBean(ProtocolTaskContextStore.class));
                            context.getBean(ProtocolSessionRegistry.class)
                                    .registerOrVerify("conv-1", "u1", "worker", "planner");
                            assertNotNull(
                                    shared.get(
                                            List.of("agent-protocol", "session-registry"),
                                            "conv-1"),
                                    "the session must land in the configured shared store");
                        });
    }

    /**
     * The collaborator split is reported at startup, not enforced: nothing can prove how many
     * processes read the store, so refusing to start would reject a valid single-process
     * deployment.
     */
    @Test
    void aSharedStoreStartsEvenWhenTheEventBusIsProcessLocal() {
        InMemoryStore shared = new InMemoryStore();
        ProtocolStores stores = ProtocolStores.on(shared);

        contextRunner
                .withBean(ProtocolStores.class, () -> stores)
                .run(
                        context -> {
                            assertNull(
                                    context.getStartupFailure(),
                                    "a shared/local split must start: "
                                            + context.getStartupFailure());
                            assertSame(
                                    stores.taskRepository(),
                                    context.getBean(ProtocolTaskRepository.class));
                            assertFalse(
                                    context.getBean(AgentProtocolEventBus.class).isDistributed(),
                                    "the default bus stays process-local; only the split is"
                                            + " logged");
                        });
    }

    /**
     * Persisting records while keeping leases in memory is a legitimate single-process choice:
     * after a restart the orphaned {@code running} rows are settled by the read-side repair.
     */
    @Test
    void aMixedCollaboratorSetStartsAndKeepsTheLocalBean() {
        InMemoryStore shared = new InMemoryStore();
        ProtocolStores stores = ProtocolStores.on(shared);
        ProtocolTaskRunRegistry localRegistry = InMemoryProtocolTaskRunRegistry.inMemory();

        contextRunner
                .withBean(ProtocolStores.class, () -> stores)
                .withBean(ProtocolTaskRunRegistry.class, () -> localRegistry)
                .run(
                        context -> {
                            assertNull(
                                    context.getStartupFailure(),
                                    "a mixed set must start: " + context.getStartupFailure());
                            assertSame(
                                    localRegistry, context.getBean(ProtocolTaskRunRegistry.class));
                        });
    }

    @Test
    void keepsUserCollaboratorsWhenProvided() {
        ProtocolTaskRunRegistry customRegistry = InMemoryProtocolTaskRunRegistry.inMemory();
        ProtocolTaskContextStore customStore = BaseStoreProtocolTaskContextStore.inMemory();

        contextRunner
                .withBean(ProtocolTaskRunRegistry.class, () -> customRegistry)
                .withBean(ProtocolTaskContextStore.class, () -> customStore)
                .run(
                        context -> {
                            assertSame(
                                    customRegistry, context.getBean(ProtocolTaskRunRegistry.class));
                            assertSame(
                                    customStore, context.getBean(ProtocolTaskContextStore.class));
                        });
    }

    /**
     * Turning {@code enabled} on must not double up on a hand-wired store.
     *
     * <p>This is the upgrade path for an application that ran with {@code enabled=false} and built
     * its own store, controller and sweeper by hand: flipping the switch has to leave exactly one of
     * each, and the framework's sweeper has to attach to the store that is already there rather than
     * to a second one nobody wired.
     */
    @Test
    void aHandWiredTaskStoreIsKeptAndStillGetsASweeper() {
        ProtocolTaskRepository repository =
                new BaseStoreProtocolTaskRepository(new InMemoryStore());
        AgentFactory factory = request -> null;
        AgentProtocolTaskStore handWired = new AgentProtocolTaskStore(factory, repository);

        contextRunner
                .withBean(AgentProtocolTaskStore.class, () -> handWired)
                .run(
                        context -> {
                            assertNull(
                                    context.getStartupFailure(),
                                    "a hand-wired store must not collide: "
                                            + context.getStartupFailure());
                            assertEquals(
                                    1,
                                    context.getBeansOfType(AgentProtocolTaskStore.class).size(),
                                    "exactly one store: the hand-wired one");
                            assertSame(handWired, context.getBean(AgentProtocolTaskStore.class));
                            assertEquals(
                                    1,
                                    context.getBeansOfType(AgentProtocolController.class).size());
                            assertEquals(
                                    1, context.getBeansOfType(AgentProtocolSweeper.class).size());
                            assertFalse(
                                    context.getBean(AgentProtocolSweeper.class).isEnabled(),
                                    "the default interval is 0, so the sweeper stays inert");
                        });
    }

    /**
     * Two controllers would map the same request paths and fail the context at startup, so a
     * user-declared controller has to replace the auto-configured one outright.
     */
    @Test
    void aHandWiredControllerReplacesTheAutoConfiguredOne() {
        ProtocolTaskRepository repository =
                new BaseStoreProtocolTaskRepository(new InMemoryStore());
        AgentProtocolTaskStore handWired = new AgentProtocolTaskStore(request -> null, repository);
        AgentProtocolController controller =
                new AgentProtocolController(handWired, new AgentProtocolProperties());

        contextRunner
                .withBean(AgentProtocolTaskStore.class, () -> handWired)
                .withBean(AgentProtocolController.class, () -> controller)
                .run(
                        context -> {
                            assertNull(
                                    context.getStartupFailure(),
                                    "two controllers would fail with an ambiguous mapping: "
                                            + context.getStartupFailure());
                            assertEquals(
                                    1,
                                    context.getBeansOfType(AgentProtocolController.class).size());
                            assertSame(
                                    controller,
                                    context.getBean(AgentProtocolController.class),
                                    "the user-declared controller wins");
                        });
    }

    /**
     * The state collaborators come from {@code ProtocolStores}; the execution-plane collaborators
     * come from beans of their own type.
     *
     * <p>There is exactly one way to replace a lease registry or an event bus. {@code
     * ProtocolStores} does not carry a second copy, so a deployment that declares both cannot end up
     * with one of them silently unused depending on bean processing order.
     */
    @Test
    void declaredRegistryAndBusWinWhileProtocolStoresSuppliesTheStateCollaborators() {
        ProtocolStores stores = ProtocolStores.on(new InMemoryStore());
        ProtocolTaskRunRegistry registry = SharedTestRunRegistry.shared(new InMemoryStore());
        AgentProtocolEventBus bus = new TestEventBus();

        contextRunner
                .withBean(ProtocolStores.class, () -> stores)
                .withBean(ProtocolTaskRunRegistry.class, () -> registry)
                .withBean(AgentProtocolEventBus.class, () -> bus)
                .run(
                        context -> {
                            assertSame(registry, context.getBean(ProtocolTaskRunRegistry.class));
                            assertSame(bus, context.getBean(AgentProtocolEventBus.class));
                            assertSame(
                                    stores.taskRepository(),
                                    context.getBean(ProtocolTaskRepository.class),
                                    "the state collaborators still come from the shared store");
                        });
    }

    @Test
    void callerParentIdentityIsOffByDefault() {
        contextRunner.run(
                context ->
                        assertFalse(
                                context.getBean(AgentProtocolProperties.class)
                                        .isUseCallerParentIdentity()));
    }

    @Test
    void bindsCallerParentIdentityFlag() {
        contextRunner
                .withPropertyValues("agentscope.agent-protocol.use-caller-parent-identity=true")
                .run(
                        context ->
                                assertTrue(
                                        context.getBean(AgentProtocolProperties.class)
                                                .isUseCallerParentIdentity()));
    }

    @Test
    void resumeLeaseWaitDefaultsToTwoSeconds() {
        contextRunner.run(
                context ->
                        assertEquals(
                                2_000L,
                                context.getBean(AgentProtocolProperties.class)
                                        .getResumeLeaseWaitMs()));
    }

    @Test
    void bindsResumeLeaseWait() {
        contextRunner
                .withPropertyValues("agentscope.agent-protocol.resume-lease-wait-ms=750")
                .run(
                        context ->
                                assertEquals(
                                        750L,
                                        context.getBean(AgentProtocolProperties.class)
                                                .getResumeLeaseWaitMs()));
    }

    @Test
    void timingDefaultsMatchTheDocumentedContract() {
        contextRunner.run(
                context -> {
                    AgentProtocolProperties properties =
                            context.getBean(AgentProtocolProperties.class);
                    assertEquals(60_000L, properties.getRunLeaseTtlMs());
                    assertEquals(20_000L, properties.getRunHeartbeatIntervalMs());
                    assertEquals(500L, properties.getCancelCheckIntervalMs());
                    assertEquals(86_400_000L, properties.getConfirmTimeoutMs());
                });
    }

    @Test
    void bindsEveryTimingProperty() {
        contextRunner
                .withPropertyValues(
                        "agentscope.agent-protocol.run-lease-ttl-ms=61000",
                        "agentscope.agent-protocol.run-heartbeat-interval-ms=21000",
                        "agentscope.agent-protocol.cancel-check-interval-ms=750",
                        "agentscope.agent-protocol.confirm-timeout-ms=90000")
                .run(
                        context -> {
                            AgentProtocolProperties properties =
                                    context.getBean(AgentProtocolProperties.class);
                            assertEquals(61_000L, properties.getRunLeaseTtlMs());
                            assertEquals(21_000L, properties.getRunHeartbeatIntervalMs());
                            assertEquals(750L, properties.getCancelCheckIntervalMs());
                            assertEquals(90_000L, properties.getConfirmTimeoutMs());
                        });
    }

    private static final class TestEventBus implements AgentProtocolEventBus {

        @Override
        public RemoteAgentEvent publish(String taskId, RemoteAgentEvent event) {
            return event;
        }

        @Override
        public Flux<RemoteAgentEvent> subscribe(String taskId, long fromSeq) {
            return Flux.fromIterable(List.of());
        }

        @Override
        public void complete(String taskId) {}
    }

    private static String rootMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null) {
            current = current.getCause();
        }
        return current.getMessage() == null ? "" : current.getMessage();
    }
}
