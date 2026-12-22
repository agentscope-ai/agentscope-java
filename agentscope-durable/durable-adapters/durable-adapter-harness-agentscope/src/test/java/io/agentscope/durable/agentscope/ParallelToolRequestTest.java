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
package io.agentscope.durable.agentscope;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.model.transport.HttpRequest;
import io.agentscope.core.model.transport.HttpResponse;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableMessages;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.SessionBackend;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.harness.agent.HarnessAgent;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ParallelToolRequestTest {
    @TempDir Path root;
    private final List<JsonNode> requests = new CopyOnWriteArrayList<>();

    public static final class Lookup {
        @Tool(name = "lookup", description = "Look up a value")
        public String lookup(@ToolParam(name = "key", description = "Key") String key) {
            return "result-" + key;
        }
    }

    @Test
    void plainHarnessKeepsSeparateResultsAndSendsBoth() {
        var tools = new Toolkit();
        tools.registerTool(new Lookup());
        var context = RuntimeContext.builder().userId("user").sessionId("session").build();
        try (var agent = harness(tools).stateStore(new InMemoryAgentStateStore()).build()) {
            agent.call("look up both", context).block(Duration.ofSeconds(30));
            var results =
                    agent.getDelegate().getAgentState(context).getContext().stream()
                            .filter(msg -> msg.getRole() == MsgRole.TOOL)
                            .toList();
            assertEquals(
                    List.of(1, 1),
                    results.stream()
                            .map(msg -> msg.getContentBlocks(ToolResultBlock.class).size())
                            .toList());
            assertFollowUpSentBothResults();
        }
    }

    @Test
    void replacementSendsBothResultsAfterReverseOrderReplies() {
        var key = new SessionKey("user", "session");
        var thread = new ThreadKey(key, "main");
        String turnId;
        try (var storage = LocalBackend.open(root.resolve("backend"));
                var first = runtime(storage)) {
            var turn = first.createSession(key, "agent").submit("request", "look up both");
            turnId = turn.turnId();
            first.tick(thread);
            assertNull(first.lastFailure(thread));
            var pending = turn.pendingInteractions();
            assertEquals(2, pending.size());
            for (var id : List.of("b", "a")) {
                var item =
                        pending.stream()
                                .filter(i -> id.equals(i.requestId()))
                                .findFirst()
                                .orElseThrow();
                turn.respondTool(
                        "reply-" + id,
                        item.id(),
                        new DurableMessages.ToolResponse(
                                id.equals("b"), List.of(new DurableMessages.Text("result-" + id))));
            }
            assertEquals(1, requests.size());
        }
        try (var storage = LocalBackend.open(root.resolve("backend"));
                var replacement = runtime(storage)) {
            var turn = replacement.getSession(key).getTurn(turnId);
            replacement.start();
            var result = turn.await(Duration.ofSeconds(30)).toCompletableFuture().join();
            assertEquals(TurnStatus.SUCCEEDED, result.status(), result.error());
            assertFollowUpSentBothResults();
        }
    }

    private DurableRuntime runtime(SessionBackend storage) {
        var adapter =
                AgentScopeAdapter.forHarness(
                        binding -> {
                            var tools = new Toolkit();
                            tools.registerSchema(
                                    ToolSchema.builder()
                                            .name("lookup")
                                            .description("Look up a value")
                                            .parameters(
                                                    Map.of(
                                                            "type",
                                                            "object",
                                                            "properties",
                                                            Map.of(
                                                                    "key",
                                                                    Map.of("type", "string"))))
                                            .build());
                            return harness(tools);
                        },
                        Map.of());
        return DurableRuntime.builder().backend(storage).harness("agent", "v1", adapter).build();
    }

    private HarnessAgent.Builder harness(Toolkit tools) {
        var transport = mock(HttpTransport.class);
        when(transport.execute(any(HttpRequest.class)))
                .thenAnswer(
                        invocation -> {
                            HttpRequest request = invocation.getArgument(0);
                            requests.add(DurableJson.parse(request.getBody()).required("messages"));
                            String response =
                                    requests.size() == 1
                                            ? """
                                            {"id":"m1","choices":[{"index":0,"finish_reason":"tool_calls","message":{
                                              "role":"assistant","tool_calls":[
                                                {"id":"a","type":"function","function":{"name":"lookup","arguments":"{\\"key\\":\\"a\\"}"}},
                                                {"id":"b","type":"function","function":{"name":"lookup","arguments":"{\\"key\\":\\"b\\"}"}}
                                              ]}}]}
                                            """
                                            : """
                                            {"id":"m2","choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"done"}}]}
                                            """;
                            return HttpResponse.builder().statusCode(200).body(response).build();
                        });
        var model =
                OpenAIChatModel.builder()
                        .apiKey("test")
                        .modelName("fixture")
                        .httpTransport(transport)
                        .stream(false)
                        .build();
        return HarnessAgent.builder()
                .name("fixture")
                .model(model)
                .toolkit(tools)
                .permissionContext(
                        PermissionContextState.builder().mode(PermissionMode.BYPASS).build())
                .workspace(root)
                .disableMemoryTools()
                .disableMemoryHooks()
                .disableCompaction()
                .disableToolResultEviction();
    }

    private void assertFollowUpSentBothResults() {
        assertEquals(2, requests.size());
        var messages = requests.get(1);
        var toolMessages = messages.findParents("tool_call_id");
        assertEquals(1, messages.findValues("tool_calls").size());
        var calls = messages.findValue("tool_calls");
        assertEquals(2, calls.size());
        assertEquals("a", calls.get(0).required("id").asText());
        assertEquals("b", calls.get(1).required("id").asText());
        assertEquals(
                List.of("a", "b"),
                toolMessages.stream().map(msg -> msg.required("tool_call_id").asText()).toList());
        for (var msg : toolMessages) {
            assertEquals("tool", msg.required("role").asText());
            assertTrue(
                    msg.required("content")
                            .toString()
                            .contains("result-" + msg.required("tool_call_id").asText()),
                    msg::toString);
        }
    }
}
