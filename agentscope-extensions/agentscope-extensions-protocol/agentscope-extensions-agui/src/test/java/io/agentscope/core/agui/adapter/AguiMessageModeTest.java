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
package io.agentscope.core.agui.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.InputMessageMode;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agui.model.AguiMessage;
import io.agentscope.core.agui.model.RunAgentInput;
import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.message.Msg;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;

/** Tests for how the AG-UI adapter handles the declared {@link InputMessageMode}. */
@SuppressWarnings("unchecked")
class AguiMessageModeTest {

    /** A transcript a full-history front end resends: earlier turns plus the new message. */
    private static final List<AguiMessage> RESENT_HISTORY =
            List.of(
                    AguiMessage.userMessage("msg-1", "first"),
                    AguiMessage.assistantMessage("msg-2", "done"),
                    AguiMessage.toolMessage("msg-3", "tool-1", "approved"),
                    AguiMessage.userMessage("msg-4", "again"));

    @ParameterizedTest
    @EnumSource(InputMessageMode.class)
    void passesRequestMessagesThroughUnchangedInEveryMode(InputMessageMode mode) {
        CapturedCall captured = runWith(AguiAdapterConfig.builder().messageMode(mode).build());

        // The mode is a declaration, not a processing switch: the agent sees every message.
        assertEquals(
                List.of("msg-1", "msg-2", "msg-3", "msg-4"),
                captured.msgs().stream().map(Msg::getId).toList());
        assertEquals(mode, captured.context().get(InputMessageMode.class));
    }

    @Test
    void defaultConfigDeclaresFullMode() {
        CapturedCall captured = runWith(AguiAdapterConfig.defaultConfig());

        assertEquals(InputMessageMode.FULL, captured.context().get(InputMessageMode.class));
    }

    @Test
    void adapterDeclarationReplacesTheValueACallerContextCarries() {
        // The adapter builds this call's input, so its declaration is the authoritative one.
        RuntimeContext callerContext =
                RuntimeContext.builder()
                        .put(InputMessageMode.class, InputMessageMode.INCREMENTAL)
                        .build();

        CapturedCall captured = runWith(AguiAdapterConfig.defaultConfig(), callerContext);

        assertEquals(InputMessageMode.FULL, captured.context().get(InputMessageMode.class));
        assertEquals(InputMessageMode.INCREMENTAL, callerContext.get(InputMessageMode.class));
    }

    private static CapturedCall runWith(AguiAdapterConfig config) {
        return runWith(config, null);
    }

    private static CapturedCall runWith(AguiAdapterConfig config, RuntimeContext callerContext) {
        ReActAgent agent = mock(ReActAgent.class);
        ArgumentCaptor<List<Msg>> msgsCaptor = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<RuntimeContext> contextCaptor =
                ArgumentCaptor.forClass(RuntimeContext.class);
        when(agent.streamEvents(msgsCaptor.capture(), contextCaptor.capture()))
                .thenReturn(Flux.just(new AgentEndEvent("reply-1")));

        RunAgentInput input =
                RunAgentInput.builder()
                        .threadId("thread-mode")
                        .runId("run-mode")
                        .messages(RESENT_HISTORY)
                        .build();
        new AguiAgentAdapter(agent, config).run(input, callerContext).collectList().block();

        return new CapturedCall(msgsCaptor.getValue(), contextCaptor.getValue());
    }

    private record CapturedCall(List<Msg> msgs, RuntimeContext context) {}
}
