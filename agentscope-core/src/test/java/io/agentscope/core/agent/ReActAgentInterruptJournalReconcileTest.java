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
package io.agentscope.core.agent;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Cancelling a call while a local tool is running leaves that dispatch journal-uncertain, and
 * the journal refuses every later state write on the session until someone runs an explicit
 * {@code ThreadRecovery.reconcile} — which applications holding only the agent cannot do. One
 * "Stop generating" click therefore bricked the session (#4448). The next call now reconciles
 * the abandoned local-tool outcomes itself before the recorder enforces the gate.
 */
class ReActAgentInterruptJournalReconcileTest {

    @Test
    void interruptDuringAToolCallReconcilesTheJournalForTheNextCall() throws Exception {
        InMemoryThreadJournalStore store = new InMemoryThreadJournalStore();
        CountDownLatch toolStarted = new CountDownLatch(1);
        CountDownLatch releaseTool = new CountDownLatch(1);
        ToolBase parked =
                new ToolBase(
                        "parked_tool",
                        "parks until released",
                        Map.of(
                                "type",
                                "object",
                                "properties",
                                Map.of("query", Map.of("type", "string"))),
                        false,
                        true,
                        false,
                        null,
                        false,
                        false) {
                    @Override
                    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                        toolStarted.countDown();
                        try {
                            releaseTool.await(30, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return Mono.just(ToolResultBlock.text("done"));
                    }
                };
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(parked);

        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("stub");
        when(model.stream(anyList(), any(), any()))
                .thenReturn(Flux.just(toolCallChunk("t1", "parked_tool", Map.of("query", "x"))))
                .thenReturn(Flux.just(stopChunk("t2", "recovered")));

        ReActAgent agent =
                ReActAgent.builder()
                        .name("reconcile-test")
                        .model(model)
                        .toolkit(toolkit)
                        .threadJournalStore(store)
                        .stateStore(new InMemoryAgentStateStore())
                        .permissionContext(PermissionContextState.builder().build())
                        .build();
        RuntimeContext ctx = RuntimeContext.builder().userId("u").sessionId("s1").build();

        Disposable subscription =
                agent.streamEvents(
                                List.of(Msg.builder().role(MsgRole.USER).textContent("go").build()),
                                ctx)
                        .subscribe();
        assertTrue(toolStarted.await(10, TimeUnit.SECONDS), "the tool never started");
        subscription.dispose();
        // Applications signal the stop from doOnCancel, mirroring the reported flow.
        agent.interrupt(ctx);
        releaseTool.countDown();

        // The very next call on the same session must get past the reconcile gate.
        Msg reply =
                agent.call(
                                List.of(
                                        Msg.builder()
                                                .role(MsgRole.USER)
                                                .textContent("continue")
                                                .build()),
                                ctx)
                        .block(Duration.ofSeconds(30));
        assertNotNull(reply, "the next call must proceed after the interrupt reconcile");
    }

    private static ChatResponse toolCallChunk(String id, String toolName, Map<String, Object> in) {
        String contentJson = io.agentscope.core.util.JsonUtils.getJsonCodec().toJson(in);
        ToolUseBlock tc =
                ToolUseBlock.builder()
                        .id("tc-" + id)
                        .name(toolName)
                        .input(in)
                        .content(contentJson)
                        .build();
        return new ChatResponse(id, List.of(tc), null, Map.of(), "tool_use");
    }

    private static ChatResponse stopChunk(String id, String text) {
        return new ChatResponse(
                id, List.of(TextBlock.builder().text(text).build()), null, Map.of(), "stop");
    }
}
