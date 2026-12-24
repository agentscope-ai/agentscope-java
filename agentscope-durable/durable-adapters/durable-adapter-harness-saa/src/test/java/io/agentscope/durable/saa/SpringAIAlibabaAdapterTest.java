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
package io.agentscope.durable.saa;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.action.NodePause;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import io.agentscope.durable.DelegationExecutor;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableMessages;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableSettings;
import io.agentscope.durable.DurableTypes.Commit;
import io.agentscope.durable.DurableTypes.CommitReceipt;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadBinding;
import io.agentscope.durable.DurableTypes.ToolExecutionStatus;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.HarnessContext;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.definition.ToolDefinition;
import reactor.core.publisher.Flux;

class SpringAIAlibabaAdapterTest {
    @TempDir Path directory;
    final SessionKey session = new SessionKey("shop", "order-42");
    final AtomicInteger refunds = new AtomicInteger();

    private TransactionalSessionBackend store() {
        return new TransactionalSessionBackend(
                JdbcRecordStore.sqlite(directory.resolve("graph.db")));
    }

    private StateGraph refund() throws Exception {
        return new StateGraph()
                .addNode(
                        "refund",
                        state -> {
                            refunds.incrementAndGet();
                            return CompletableFuture.completedFuture(
                                    Map.of("output", "paid " + state.value("input").orElseThrow()));
                        })
                .addEdge(StateGraph.START, "refund")
                .addEdge("refund", StateGraph.END);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aSnapshotBecomesAuthoritativeOnlyAtCommit(boolean after) throws Exception {
        var adapter = SpringAIAlibabaAdapter.forGraph(refund());
        var backend = spy(store());
        try (var runtime =
                DurableRuntime.builder()
                        .backend(backend)
                        .harness("refund", "v1", adapter)
                        .build()) {
            var turn = runtime.createSession(session, "refund").submit("submit", "order-42");
            var key = turn.threadKey();
            var lease = backend.claim(key, "first", Duration.ofMinutes(1)).orElseThrow();
            var context = new HarnessContext(backend, lease, new AtomicBoolean());
            var saved = new AtomicReference<CommitReceipt>();
            var write = new AtomicReference<Commit>();
            doAnswer(
                            invocation -> {
                                Commit command = invocation.getArgument(1);
                                if (refunds.get() == 1 && write.get() == null) {
                                    if (after)
                                        saved.set((CommitReceipt) invocation.callRealMethod());
                                    write.set(command);
                                    throw new DurableException(
                                            DurableException.Code.FENCED, "crash");
                                }
                                return invocation.callRealMethod();
                            })
                    .when(backend)
                    .commit(any(), any());
            assertThrows(Exception.class, () -> adapter.execute(context));
            assertNotNull(write.get());
            if (after) assertEquals(saved.get(), backend.commit(lease, write.get()));
            backend.release(lease, Duration.ZERO);
            var successor = backend.claim(key, "next", Duration.ofMinutes(1)).orElseThrow();
            assertThrows(
                    DurableException.class,
                    () ->
                            backend.commit(
                                    lease,
                                    new Commit(
                                            "late",
                                            write.get().expectedRevision(),
                                            write.get().checkpoint(),
                                            List.of(),
                                            List.of(),
                                            List.of(),
                                            List.of(),
                                            TurnStatus.RUNNING,
                                            null,
                                            null,
                                            null)));
            adapter.execute(new HarnessContext(backend, successor, new AtomicBoolean()));
            assertEquals("paid order-42", turn.status().output().asText());
            assertEquals(after ? 1 : 2, refunds.get());
        }
    }

    @Test
    void modelLimitStopsAnOpaqueAgentBeforeGraphExecution() throws Exception {
        var calls = new AtomicInteger();
        var adapter = SpringAIAlibabaAdapter.forAgent(agent(calls)).withDurableTools();
        try (var runtime =
                DurableRuntime.builder()
                        .backend(store())
                        .harness("graph", "1", adapter)
                        .settings(k -> DurableSettings.builder().maxTokensPerTurn(100).build())
                        .build()) {
            var turn = runtime.createSession(session, "graph").submit("r", "refund");
            runtime.tick(turn.threadKey());
            assertEquals(TurnStatus.FAILED, turn.status().status());
            assertTrue(turn.status().error().contains("model accounting"));
            assertEquals(0, calls.get());
        }
    }

    @Test
    void resumesParallelGraphOnAnotherHost() throws Exception {
        var graph =
                new StateGraph()
                        .addNode(
                                "left",
                                state -> {
                                    refunds.incrementAndGet();
                                    return CompletableFuture.completedFuture(
                                            Map.of("left", "paid"));
                                })
                        .addNode(
                                "right",
                                (state, config) -> {
                                    if (config.metadata(RunnableConfig.HUMAN_FEEDBACK_METADATA_KEY)
                                                            .orElse(null)
                                                    instanceof InterruptionMetadata metadata
                                            && metadata.metadata("response").isPresent()) {
                                        return CompletableFuture.completedFuture(
                                                Map.of("right", "checked"));
                                    }
                                    var pause =
                                            InterruptionMetadata.builder("right", state)
                                                    .interruptionId("bank")
                                                    .build();
                                    return CompletableFuture.completedFuture(
                                            new NodePause(pause).withUpdates(Map.of()));
                                })
                        .addNode(
                                "join",
                                state ->
                                        CompletableFuture.completedFuture(
                                                Map.of(
                                                        "output",
                                                        state.value("left").orElseThrow()
                                                                + " "
                                                                + state.value("right")
                                                                        .orElseThrow())))
                        .addEdge(StateGraph.START, List.of("left", "right"))
                        .addEdge("left", "join")
                        .addEdge("right", "join")
                        .addEdge("join", StateGraph.END);
        String id;
        try (var runtime =
                DurableRuntime.builder()
                        .backend(store())
                        .harness("graph", "v1", SpringAIAlibabaAdapter.forGraph(graph))
                        .build()) {
            var turn = runtime.createSession(session, "graph").submit("r", "order-42");
            runtime.tick(turn.threadKey());
            id = turn.turnId();
            assertEquals(TurnStatus.WAITING, turn.status().status(), turn.status().toString());
            assertEquals(1, refunds.get());
        }
        try (var runtime =
                DurableRuntime.builder()
                        .backend(store())
                        .harness("graph", "v1", SpringAIAlibabaAdapter.forGraph(graph))
                        .build()) {
            var turn = runtime.getSession(session).mainThread().getTurn(id);
            assertEquals(
                    DurableException.Code.INVALID,
                    assertThrows(DurableException.class, () -> turn.steer("steer", "extra"))
                            .code());
            turn.signal("signal", "x.graph.bank", DurableJson.value("ok"));
            runtime.tick(turn.threadKey());
            assertEquals(TurnStatus.SUCCEEDED, turn.status().status(), turn.status().toString());
            assertEquals("paid checked", turn.status().output().asText());
            assertFalse(turn.usage().total().complete());
            assertEquals(1, refunds.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void delegatedWorkReleasesTheOnlySlot(boolean agent) throws Exception {
        var backend = store();
        var calls = new AtomicInteger();
        var outer =
                agent
                        ? SpringAIAlibabaAdapter.forAgent(agent(calls))
                        : SpringAIAlibabaAdapter.forGraph(
                                new StateGraph()
                                        .addNode(
                                                "child",
                                                DurableGraphTool.node(
                                                        "refund",
                                                        "children",
                                                        state ->
                                                                DurableJson.value(
                                                                        DurableMessages.Input.text(
                                                                                "order-42")),
                                                        "output"))
                                        .addEdge(StateGraph.START, "child")
                                        .addEdge("child", StateGraph.END));
        var child = SpringAIAlibabaAdapter.forGraph(refund());
        try (var runtime =
                DurableRuntime.builder()
                        .backend(backend)
                        .parallelism(1)
                        .pollInterval(Duration.ofMillis(20))
                        .onError((key, error) -> error.printStackTrace())
                        .executor(
                                "children",
                                DelegationExecutor.isolated(
                                        backend,
                                        new ThreadBinding(
                                                "inner", "v1", child.capabilities().stateVersion()),
                                        1))
                        .harness("outer", "v1", outer.withDurableTools())
                        .harness("inner", "v1", child)
                        .build()) {
            var turn = runtime.createSession(session, "outer").submit("r", "order-42");
            runtime.start();
            var result = turn.await(Duration.ofSeconds(8)).toCompletableFuture().get();
            assertEquals(TurnStatus.SUCCEEDED, result.status(), result.toString());
            assertEquals("paid order-42", result.output().asText());
            assertEquals(1, refunds.get());
            assertEquals(agent ? 2 : 0, calls.get());
            var tool = turn.taskGraph().tools().get(0);
            assertTrue(tool.applied());
            assertFalse(tool.child().thread().equals(turn.threadKey()));
        }
    }

    private SpringAIAlibabaAdapter parent() throws Exception {
        return SpringAIAlibabaAdapter.forGraph(
                        new StateGraph()
                                .addNode(
                                        "delegate",
                                        DurableGraphTool.node(
                                                "refund",
                                                "children",
                                                state ->
                                                        DurableJson.value(
                                                                DurableMessages.Input.text(
                                                                        "order-42")),
                                                "output"))
                                .addEdge(StateGraph.START, "delegate")
                                .addEdge("delegate", StateGraph.END))
                .withDurableTools();
    }

    @Test
    void depthLimitPreventsGrandchildAdmission() throws Exception {
        var backend = store();
        var parent = parent();
        try (var runtime =
                DurableRuntime.builder()
                        .backend(backend)
                        .executor(
                                "children",
                                DelegationExecutor.isolated(
                                        backend,
                                        new ThreadBinding(
                                                "outer",
                                                "v1",
                                                parent.capabilities().stateVersion()),
                                        1))
                        .releaseDelay(Duration.ZERO)
                        .harness("outer", "v1", parent)
                        .build()) {
            var turn = runtime.createSession(session, "outer").submit("outer", "order-42");
            runtime.tick(turn.threadKey());
            runtime.tick(turn.threadKey());
            var child = turn.taskGraph().tools().get(0).child();
            runtime.tick(child.thread());
            runtime.tick(child.thread());
            var tool =
                    runtime.getSession(session)
                            .getThread(child.thread().threadId())
                            .getTurn(child.turnId())
                            .taskGraph()
                            .tools()
                            .get(0);
            assertEquals(ToolExecutionStatus.DENIED, tool.status());
            assertNull(tool.child());
            assertEquals(TurnStatus.FAILED, backend.turn(child.thread(), child.turnId()).status());
        }
    }

    @Test
    void parentCancelAfterRestartSettlesTheOriginalChild() throws Exception {
        var parent = parent();
        var child = SpringAIAlibabaAdapter.forGraph(refund());
        for (int phase = 0; phase < 2; phase++) {
            var backend = store();
            try (var runtime =
                    DurableRuntime.builder()
                            .backend(backend)
                            .executor(
                                    "children",
                                    DelegationExecutor.isolated(
                                            backend,
                                            new ThreadBinding(
                                                    "inner",
                                                    "v1",
                                                    child.capabilities().stateVersion()),
                                            1))
                            .releaseDelay(Duration.ZERO)
                            .harness("outer", "v1", parent)
                            .harness("inner", "v1", child)
                            .build()) {
                var turn = runtime.createSession(session, "outer").submit("parent", "order-42");
                if (phase == 0) {
                    runtime.tick(turn.threadKey());
                    runtime.tick(turn.threadKey());
                    assertNotNull(turn.taskGraph().tools().get(0).child());
                    turn.cancel("cancel-42");
                } else {
                    var link = turn.taskGraph().tools().get(0).child();
                    runtime.tick(turn.threadKey());
                    runtime.tick(link.thread());
                    runtime.tick(turn.threadKey());
                    assertEquals(TurnStatus.CANCELLED, turn.status().status());
                    assertEquals(
                            TurnStatus.CANCELLED,
                            backend.turn(link.thread(), link.turnId()).status());
                    assertEquals(0, refunds.get());
                }
            }
        }
    }

    private ReactAgent agent(AtomicInteger count) {
        ChatModel model =
                new ChatModel() {
                    public ChatResponse call(Prompt prompt) {
                        int attempt = count.incrementAndGet();
                        AssistantMessage reply;
                        if (attempt == 1) {
                            var arguments =
                                    DurableJson.value(DurableMessages.Input.text("order-42"))
                                            .toString();
                            reply =
                                    AssistantMessage.builder()
                                            .content("")
                                            .toolCalls(
                                                    List.of(
                                                            new AssistantMessage.ToolCall(
                                                                    "c1",
                                                                    "function",
                                                                    "refund",
                                                                    arguments)))
                                            .build();
                        } else {
                            var message =
                                    (ToolResponseMessage)
                                            prompt.getInstructions()
                                                    .get(prompt.getInstructions().size() - 1);
                            reply =
                                    new AssistantMessage(
                                            message.getResponses().get(0).responseData());
                        }
                        return new ChatResponse(List.of(new Generation(reply)));
                    }

                    public Flux<ChatResponse> stream(Prompt prompt) {
                        return Flux.just(call(prompt));
                    }
                };
        var tool =
                new DurableGraphTool(
                        ToolDefinition.builder()
                                .name("refund")
                                .description("Refund order")
                                .inputSchema("{\"type\":\"object\"}")
                                .build(),
                        "children");
        return ReactAgent.builder().name("orders").model(model).tools(tool).build();
    }
}
