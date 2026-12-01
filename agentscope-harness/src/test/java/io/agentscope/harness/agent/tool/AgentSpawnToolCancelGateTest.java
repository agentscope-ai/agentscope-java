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
package io.agentscope.harness.agent.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.coordination.CancelAwareExecutionHost;
import io.agentscope.harness.agent.coordination.CancelIntent;
import io.agentscope.harness.agent.coordination.CancelIntentStore;
import io.agentscope.harness.agent.coordination.InMemoryCancelIntentStore;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/** The spawn tool reads the same cancel intent the gateway records. */
class AgentSpawnToolCancelGateTest {

    @Test
    @DisplayName("the explicit gate key wins over the session id")
    void gateKeyPrefersExplicitValue() {
        RuntimeContext rc =
                RuntimeContext.builder()
                        .sessionId("session-1")
                        .put(CancelAwareExecutionHost.GATE_KEY_CONTEXT_KEY, "canonical-key")
                        .build();
        assertEquals("canonical-key", AgentSpawnTool.cancelGateKey(rc));
    }

    @Test
    @DisplayName("without a gateway key the session id is the gate key")
    void gateKeyFallsBackToSession() {
        RuntimeContext rc = RuntimeContext.builder().sessionId("session-1").build();
        assertEquals("session-1", AgentSpawnTool.cancelGateKey(rc));
        assertNull(AgentSpawnTool.cancelGateKey(null));
    }

    @Test
    @DisplayName("an unconfigured store never reports a cancellation")
    void noStoreMeansNoCancellation() {
        assertFalse(AgentSpawnTool.isCancelRequested(null, "session-1"));
        assertFalse(AgentSpawnTool.isCancelRequested(new InMemoryCancelIntentStore(), null));
    }

    @Test
    @DisplayName("a recorded intent for the gate key is observed before dispatch")
    void recordedIntentIsObserved() {
        InMemoryCancelIntentStore store = new InMemoryCancelIntentStore();
        store.request("session-1", CancelIntent.sessionScoped("test", Duration.ofMinutes(1)))
                .block();

        assertTrue(AgentSpawnTool.isCancelRequested(store, "session-1"));
        assertFalse(AgentSpawnTool.isCancelRequested(store, "session-2"));
    }

    @Test
    @DisplayName("a stuck cancel lookup is bounded by the polling budget")
    void cancelLookupUsesThePollingBudget() {
        CancelIntentStore store = mock(CancelIntentStore.class);
        when(store.find("session-1")).thenReturn(Mono.never());

        assertTimeoutPreemptively(
                Duration.ofMillis(750),
                () -> assertFalse(AgentSpawnTool.isCancelRequested(store, "session-1", 100L)));
    }
}
