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
package io.agentscope.harness.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.test.MockModel;
import io.agentscope.core.state.InMemoryAgentStateStore;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HarnessAgentDefaultSessionTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(15);

    @TempDir Path workspace;

    private final MockModel model = new MockModel("ok");
    private final InMemoryAgentStateStore store = new InMemoryAgentStateStore();

    private HarnessAgent.Builder builder() {
        return HarnessAgent.builder()
                .name("assistant")
                .sysPrompt("Be brief")
                .workspace(workspace)
                .model(model)
                .stateStore(store);
    }

    @Test
    void callAndClearUseTheConfiguredDefault() {
        RuntimeContext ctx = RuntimeContext.empty();
        try (HarnessAgent agent = builder().defaultSessionId("conversation").build()) {
            agent.call("remember-381", ctx).block(TIMEOUT);
            assertTrue(store.exists(null, "conversation"));
            assertFalse(store.exists(null, "assistant"));
            assertFalse(agent.getDelegate().getAgentState(ctx).getContext().isEmpty());

            agent.clearContext(ctx);
            agent.call("next", ctx).block(TIMEOUT);
            assertTrue(
                    model.getLastMessages().stream()
                            .noneMatch(msg -> msg.getTextContent().contains("remember-381")));
            assertNull(ctx.getSessionId());
        }
    }

    @Test
    void blankSessionAndExplicitSessionStayIsolatedForStreaming() {
        RuntimeContext blank = RuntimeContext.builder().userId("alice").sessionId(" ").build();
        RuntimeContext explicit = RuntimeContext.builder().userId("alice").sessionId("old").build();
        try (HarnessAgent agent = builder().defaultSessionId("conversation").build()) {
            agent.streamEvents("first", blank).blockLast(TIMEOUT);
            agent.streamEvents("second", explicit).blockLast(TIMEOUT);
            assertTrue(store.exists("alice", "conversation"));
            assertTrue(store.exists("alice", "old"));
            assertFalse(store.exists("alice", "assistant"));
            assertEquals(" ", blank.getSessionId());

            agent.clearContext(blank);
            assertTrue(agent.getDelegate().getAgentState(blank).getContext().isEmpty());
            assertFalse(agent.getDelegate().getAgentState(explicit).getContext().isEmpty());
        }
    }

    @Test
    void nameRemainsTheFallbackWhenNoDefaultIsConfigured() {
        try (HarnessAgent agent = builder().build()) {
            agent.call("hi", RuntimeContext.empty()).block(TIMEOUT);
            assertTrue(store.exists(null, "assistant"));
        }
    }
}
