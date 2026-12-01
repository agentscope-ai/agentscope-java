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
package io.agentscope.harness.agent.coordination;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.gateway.HarnessGateway;
import io.agentscope.harness.agent.gateway.MsgContext;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * A turn must start with a clean slate on both entry points.
 *
 * <p>{@code call} and {@code streamEvents} take different gateway paths, and a session-scoped intent
 * left behind by an earlier stop matches whichever turn is current. Clearing only one path means a
 * stop can kill the turn that replaces it — the failure looks like "the session is dead for a
 * while", and it is invisible until someone stops a turn and immediately sends a message.
 */
class HarnessGatewayStaleIntentTest {

    @Test
    @DisplayName("a streaming turn discards a stop left behind by an earlier turn")
    void streamingTurnClearsStaleIntent() {
        HarnessGateway gateway = HarnessGateway.create();
        HarnessAgent agent = mock(HarnessAgent.class);
        when(agent.getName()).thenReturn("stale-stream");
        when(agent.streamEvents(anyList(), any(RuntimeContext.class))).thenReturn(Flux.empty());
        when(agent.call(anyList(), any(RuntimeContext.class)))
                .thenReturn(Mono.just(Msg.builder().textContent("ok").build()));
        gateway.bindMainAgent(agent);

        MsgContext context = new MsgContext("chatui", null, "stale-stream", null, null, Map.of());
        gateway.getCancelIntentStore()
                .request(
                        context.canonicalKey(),
                        CancelIntent.sessionScoped("old-stop", Duration.ofMinutes(5)))
                .block();

        gateway.runStream(context, List.of(), null).blockLast(Duration.ofSeconds(5));

        assertTrue(
                gateway.getCancelIntentStore().find(context.canonicalKey()).block().isEmpty(),
                "an intent from a previous turn must not survive into the streaming turn");
    }

    @Test
    @DisplayName("a non-streaming turn does the same")
    void callTurnClearsStaleIntent() {
        HarnessGateway gateway = HarnessGateway.create();
        HarnessAgent agent = mock(HarnessAgent.class);
        when(agent.getName()).thenReturn("stale-call");
        when(agent.call(anyList(), any(RuntimeContext.class)))
                .thenReturn(Mono.just(Msg.builder().textContent("ok").build()));
        when(agent.streamEvents(anyList(), any(RuntimeContext.class)))
                .thenReturn(Flux.<AgentEvent>empty());
        gateway.bindMainAgent(agent);

        MsgContext context = new MsgContext("chatui", null, "stale-call", null, null, Map.of());
        gateway.getCancelIntentStore()
                .request(
                        context.canonicalKey(),
                        CancelIntent.sessionScoped("old-stop", Duration.ofMinutes(5)))
                .block();

        gateway.run(context, List.of()).block(Duration.ofSeconds(5));

        assertTrue(
                gateway.getCancelIntentStore().find(context.canonicalKey()).block().isEmpty(),
                "an intent from a previous turn must not survive into the next call");
    }
}
