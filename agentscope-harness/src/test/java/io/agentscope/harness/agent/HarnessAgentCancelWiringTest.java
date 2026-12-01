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
package io.agentscope.harness.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.AgentExecutionHost;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.harness.agent.coordination.CancelAwareExecutionHost;
import io.agentscope.harness.agent.coordination.CancelIntent;
import io.agentscope.harness.agent.coordination.CancelIntentStore;
import io.agentscope.harness.agent.coordination.InMemoryCancelIntentStore;
import io.agentscope.harness.agent.coordination.StoreBackedCancelIntentStore;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.gateway.HarnessGateway;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;

/**
 * A {@link HarnessAgent} driven without a gateway must still be able to record a stop where a
 * remote spawn will read it. These tests cover the wiring that used to live only in {@code
 * HarnessGateway}.
 */
class HarnessAgentCancelWiringTest {

    @TempDir Path workspace;

    @Test
    @DisplayName("an interrupt without a listener is recorded as an intent on the session id")
    void interruptRecordsIntent() {
        InMemoryCancelIntentStore store = new InMemoryCancelIntentStore();
        HarnessAgent agent = agent();
        agent.setCancelIntentStore(store);

        agent.interrupt("user-1", "session-1");

        assertTrue(
                store.find("session-1").block().isPresent(),
                "a bare agent must file the stop where AgentSpawnTool falls back to look");
    }

    @Test
    @DisplayName("a host listener takes precedence, because it knows the canonical gate key")
    void listenerWinsOverStore() {
        InMemoryCancelIntentStore store = new InMemoryCancelIntentStore();
        HarnessAgent agent = agent();
        agent.setCancelIntentStore(store);

        AtomicReference<String> seen = new AtomicReference<>();
        agent.setInterruptListener((userId, sessionId) -> seen.set(sessionId));

        agent.interrupt("user-1", "session-1");

        assertEquals("session-1", seen.get());
        assertTrue(
                store.find("session-1").block().isEmpty(),
                "the host records under its own key; writing here too would leave a stray intent");
    }

    @Test
    @DisplayName("a stale intent from an earlier turn does not kill the next call")
    void staleIntentDoesNotKillNextCall() {
        InMemoryCancelIntentStore store = new InMemoryCancelIntentStore();
        HarnessAgent agent = agent();
        agent.setCancelIntentStore(store);
        Instant now = Instant.now();
        store.request(
                        "session-1",
                        new CancelIntent(
                                null, "old-stop", now.minusSeconds(60), now.plusSeconds(300)))
                .block();

        agent.call(userText("hi"), RuntimeContext.builder().sessionId("session-1").build())
                .block(Duration.ofSeconds(20));

        assertTrue(
                store.find("session-1").block().isEmpty(),
                "the stop belonged to a previous turn and must not survive into this one");
    }

    @Test
    @DisplayName("the per-call context carries the store and a boundary-checking host")
    void contextReceivesCoordination() {
        InMemoryCancelIntentStore store = new InMemoryCancelIntentStore();
        HarnessAgent agent = agent();
        agent.setCancelIntentStore(store);

        RuntimeContext prepared = agent.prepareCancelCoordination(RuntimeContext.empty());

        assertSame(store, prepared.get(CancelIntentStore.class));
        assertInstanceOf(AgentExecutionHost.class, prepared.get(AgentExecutionHost.class));
        assertInstanceOf(CancelAwareExecutionHost.class, prepared.get(AgentExecutionHost.class));
    }

    @Test
    @DisplayName("the caller's context is copied, not mutated")
    void callerContextIsNotMutated() {
        HarnessAgent agent = agent();
        agent.setCancelIntentStore(new InMemoryCancelIntentStore());
        RuntimeContext original = RuntimeContext.builder().sessionId("s-1").build();

        RuntimeContext prepared = agent.prepareCancelCoordination(original);

        assertNull(
                original.get(CancelIntentStore.class),
                "mutating the caller's context would leak one call's wiring into the next");
        assertEquals("s-1", prepared.getSessionId());
        assertNotNull(prepared.get(CancelIntentStore.class));
    }

    @Test
    @DisplayName("a context a gateway already wired is left alone")
    void existingWiringIsRespected() {
        InMemoryCancelIntentStore mine = new InMemoryCancelIntentStore();
        InMemoryCancelIntentStore gateway = new InMemoryCancelIntentStore();
        HarnessAgent agent = agent();
        agent.setCancelIntentStore(mine);

        // The gateway always installs the pair: the store it reads and the host reading it.
        RuntimeContext alreadyWired = RuntimeContext.empty();
        alreadyWired.put(CancelIntentStore.class, gateway);
        alreadyWired.put(AgentExecutionHost.class, new CancelAwareExecutionHost(gateway, null));

        RuntimeContext prepared = agent.prepareCancelCoordination(alreadyWired);

        assertSame(
                gateway,
                prepared.get(CancelIntentStore.class),
                "replacing the gateway's store would file intents where nothing reads them");
    }

    @Test
    @DisplayName("an inherited store nobody watches is replaced by this agent's own")
    void inheritedStoreWithoutHostIsRewired() {
        InMemoryCancelIntentStore inherited = new InMemoryCancelIntentStore();
        InMemoryCancelIntentStore mine = new InMemoryCancelIntentStore();
        HarnessAgent agent = agent();
        agent.setCancelIntentStore(mine);

        // What an in-process subagent receives: the parent's store, its host cleared.
        RuntimeContext childContext = RuntimeContext.empty();
        childContext.put(CancelIntentStore.class, inherited);
        childContext.put(AgentExecutionHost.class, null);

        RuntimeContext prepared = agent.prepareCancelCoordination(childContext);

        assertSame(
                mine,
                prepared.get(CancelIntentStore.class),
                "the subagent's own stop must land where its own boundary checks look");
        assertInstanceOf(CancelAwareExecutionHost.class, prepared.get(AgentExecutionHost.class));
    }

    @Test
    @DisplayName("the internal gateway can be wired once and keeps that wiring")
    void internalGatewayAcceptsClusterCoordination() {
        HarnessAgent agent = agent();

        HarnessGateway first = agent.gateway();
        HarnessGateway second = agent.gateway();
        first.enableClusterCoordination(new InMemoryStore());

        assertSame(first, second, "the lazy gateway must be created once, not per call");
        assertInstanceOf(StoreBackedCancelIntentStore.class, first.getCancelIntentStore());
        assertTrue(
                first.getSessionTurnGate().isDistributed(),
                "a deployment that wires the internal gateway must get the cluster gate");
    }

    @Test
    @DisplayName("without a store the context is returned unchanged")
    void noStoreIsNoOp() {
        HarnessAgent agent = agent();
        RuntimeContext original = RuntimeContext.empty();

        assertSame(original, agent.prepareCancelCoordination(original));
        assertNull(agent.getCancelIntentStore());
    }

    private HarnessAgent agent() {
        return HarnessAgent.builder().name("cancel-wiring").model(stubModel()).build();
    }

    private static Msg userText(String text) {
        return Msg.builder()
                .role(MsgRole.USER)
                .content(TextBlock.builder().text(text).build())
                .build();
    }

    private static Model stubModel() {
        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("stub-model");
        when(model.stream(anyList(), any(), any()))
                .thenReturn(
                        Flux.just(
                                new ChatResponse(
                                        "stub-id",
                                        List.of(TextBlock.builder().text("ok").build()),
                                        null,
                                        Map.of(),
                                        "stop")));
        return model;
    }
}
