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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.ThreadKey;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.harness.agent.testing.HarnessQuiescence;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;

/**
 * {@code HarnessAgent} session routing: a configured {@code defaultSessionId} must be used when the
 * caller supplies no session id (matching what {@code clearContext} targets), while an explicit
 * session id still takes precedence. Without an explicit default, routing falls back to the agent
 * name.
 */
@HarnessQuiescence
class HarnessAgentDefaultSessionIdTest {

    @TempDir Path stateHome;
    @TempDir Path workspace;

    private String previousStateHome;

    @BeforeEach
    void overrideStateHome() throws Exception {
        previousStateHome = System.getProperty("agentscope.state.home");
        System.setProperty("agentscope.state.home", stateHome.toString());
        Files.createDirectories(workspace);
    }

    @AfterEach
    void restoreStateHome() {
        if (previousStateHome != null) {
            System.setProperty("agentscope.state.home", previousStateHome);
        } else {
            System.clearProperty("agentscope.state.home");
        }
    }

    @Test
    void defaultSessionId_usedWhenContextHasNoSessionId() {
        HarnessAgent agent = build("assistant", "conversation");
        try {
            ThreadKey key = agent.threadKey(RuntimeContext.empty());
            assertEquals("conversation", key.sessionId());
        } finally {
            agent.close();
        }
    }

    @Test
    void explicitSessionId_takesPrecedenceOverDefault() {
        HarnessAgent agent = build("assistant", "conversation");
        try {
            RuntimeContext ctx = RuntimeContext.builder().sessionId("explicit").build();
            ThreadKey key = agent.threadKey(ctx);
            assertEquals("explicit", key.sessionId());
        } finally {
            agent.close();
        }
    }

    @Test
    void sessionId_fallsBackToName_whenNoDefaultConfigured() {
        HarnessAgent agent = build("assistant", null);
        try {
            ThreadKey key = agent.threadKey(RuntimeContext.empty());
            assertEquals("assistant", key.sessionId());
        } finally {
            agent.close();
        }
    }

    private HarnessAgent build(String name, String defaultSessionId) {
        HarnessAgent.Builder builder =
                HarnessAgent.builder()
                        .name(name)
                        .journalEnabled(false)
                        .model(stubModel())
                        .workspace(workspace);
        if (defaultSessionId != null) {
            builder.defaultSessionId(defaultSessionId);
        }
        return builder.build();
    }

    private static Model stubModel() {
        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("stub-model");
        ChatResponse chunk =
                new ChatResponse(
                        "stub-id",
                        List.of(TextBlock.builder().text("done").build()),
                        null,
                        Map.of(),
                        "stop");
        when(model.stream(anyList(), any(), any())).thenReturn(Flux.just(chunk));
        return model;
    }
}
