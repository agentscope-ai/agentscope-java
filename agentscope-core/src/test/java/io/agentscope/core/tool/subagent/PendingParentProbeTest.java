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
package io.agentscope.core.tool.subagent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.test.MockModel;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.JsonFileAgentStateStore;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.ToolEmitter;
import io.agentscope.core.tool.Toolkit;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PendingParentProbeTest {
    @TempDir Path slots;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void persistedParentPendingBlockReachesCorrectChildSlot(boolean same) {
        var providerModels = new ArrayList<MockModel>();
        var store = new JsonFileAgentStateStore(slots);
        var rc = RuntimeContext.builder().userId("real-owner").sessionId("parent-s").build();
        var cfg = SubAgentConfig.builder().stateStore(store).forwardEvents(false).build();
        var tool =
                new SubAgentTool(
                        () -> {
                            var model = new MockModel("CHILD_OK");
                            providerModels.add(model);
                            return ReActAgent.builder().name("child").model(model).build();
                        },
                        cfg);
        var payload = Map.<String, Object>of("session_id", "child-s", "message", "FIRST");
        var first =
                ToolUseBlock.builder().name(tool.getName()).id("saved-call").input(payload).build();
        var firstReply =
                Msg.builder()
                        .id("assistant-reply")
                        .name("parent")
                        .role(MsgRole.ASSISTANT)
                        .content(first)
                        .build();
        var firstContext =
                RuntimeContext.builder(rc)
                        .agentState(
                                AgentState.builder()
                                        .sessionId("parent-s")
                                        .addMessage(firstReply)
                                        .build())
                        .build();
        try (var firstParent =
                ReActAgent.builder().name("parent").model(new MockModel("unused")).build()) {
            assertNotNull(
                    tool.callAsync(
                                    ToolCallParam.builder()
                                            .toolUseBlock(first)
                                            .input(payload)
                                            .agent(firstParent)
                                            .runtimeContext(firstContext)
                                            .emitter(mock(ToolEmitter.class))
                                            .build())
                            .block(Duration.ofSeconds(5)));
        }
        var original =
                store.get("real-owner", "child-s", "agent_state", AgentState.class).orElseThrow();
        var originalId =
                original.getContext().stream()
                        .filter(m -> m.getRole() == MsgRole.USER)
                        .findFirst()
                        .orElseThrow()
                        .getId();
        original.setShutdownInterrupted(true);
        original.setShutdownInputMessageIds(List.of(originalId));
        store.save("real-owner", "child-s", "agent_state", original);
        store.save(
                "other-owner",
                "child-s",
                "agent_state",
                AgentState.builder()
                        .userId("other-owner")
                        .sessionId("child-s")
                        .context(List.of(new UserMessage("WRONG SLOT")))
                        .build());

        var pending =
                same
                        ? first
                        : ToolUseBlock.builder()
                                .name(tool.getName())
                                .id("different-call")
                                .input(payload)
                                .build();
        var parent =
                AgentState.builder()
                        .userId("real-owner")
                        .sessionId("parent-s")
                        .context(
                                List.of(
                                        new UserMessage("PARENT"),
                                        same
                                                ? firstReply
                                                : Msg.builder()
                                                        .id("other-reply")
                                                        .role(MsgRole.ASSISTANT)
                                                        .name("parent")
                                                        .content(pending)
                                                        .build()))
                        .build();
        store.save("real-owner", "parent-s", "agent_state", parent);
        var replayStore = new JsonFileAgentStateStore(slots);
        var tk = new Toolkit();
        tk.registerTool(tool);
        try (var restored =
                ReActAgent.builder()
                        .name("parent")
                        .model(new MockModel("PARENT_OK"))
                        .toolkit(tk)
                        .stateStore(replayStore)
                        .build()) {
            assertNotNull(restored.call(List.of(), rc).block(Duration.ofSeconds(8)));
        }
        assertEquals(3, providerModels.size());
        var seen =
                providerModels.get(2).getLastMessages().stream()
                        .filter(m -> m.getRole() == MsgRole.USER)
                        .map(Msg::getTextContent)
                        .toList();
        assertEquals(
                same ? List.of("FIRST") : List.of("FIRST", "FIRST"),
                seen,
                "child model inputs after parent replay (same tool call: " + same + ")");
        var other =
                replayStore
                        .get("other-owner", "child-s", "agent_state", AgentState.class)
                        .orElseThrow();
        assertEquals(
                List.of("WRONG SLOT"),
                other.getContext().stream().map(Msg::getTextContent).toList());
    }
}
