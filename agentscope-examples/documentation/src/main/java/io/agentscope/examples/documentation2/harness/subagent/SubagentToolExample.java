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
package io.agentscope.examples.documentation2.harness.subagent;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.harness.agent.HarnessAgent;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import reactor.core.publisher.Flux;

/** An offline orchestrator that can look up an order only by delegating to the orders agent. */
public class SubagentToolExample {

    public static void main(String[] args) {
        try (HarnessAgent parent = orchestrator(Path.of("orders-workspace"))) {
            Msg reply =
                    parent.call(new UserMessage("Where is my order?"))
                            .block(Duration.ofSeconds(30));
            System.out.println(reply.getTextContent());
        }
    }

    static HarnessAgent orchestrator(Path workspace) {
        return HarnessAgent.builder()
                .name("orchestrator")
                .workspace(workspace)
                .stateStore(new InMemoryAgentStateStore())
                .model(
                        new DemoModel(
                                "agent_spawn",
                                Map.of(
                                        "agent_id",
                                        "orders",
                                        "task",
                                        "Check my order",
                                        "reusable",
                                        false,
                                        "timeout_seconds",
                                        15)))
                .subagentFactory(
                        "orders",
                        "Checks the current order",
                        name -> {
                            Toolkit childTools = new Toolkit();
                            childTools.registerTool(new OrderTools());
                            return ReActAgent.builder()
                                    .name(name)
                                    .stateStore(new InMemoryAgentStateStore())
                                    .model(new DemoModel("lookup_order", Map.of()))
                                    .toolkit(childTools)
                                    .build();
                        })
                .build();
    }

    public static class OrderTools {
        @Tool(name = "lookup_order", description = "Check the current order", readOnly = true)
        public String lookupOrder() {
            return "Order 42 has shipped.";
        }
    }

    /** Request one tool call and relay its actual result, without a model provider. */
    private record DemoModel(String tool, Map<String, Object> input) implements Model {
        @Override
        public String getModelName() {
            return "demo";
        }

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            for (Msg message : messages) {
                for (ToolResultBlock result : message.getContentBlocks(ToolResultBlock.class)) {
                    if (tool.equals(result.getName())) {
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(result.getOutput())
                                        .finishReason("stop")
                                        .build());
                    }
                }
            }
            ToolUseBlock call =
                    ToolUseBlock.builder()
                            .id("call-" + tool)
                            .name(tool)
                            .input(input)
                            .content(JsonUtils.getJsonCodec().toJson(input))
                            .build();
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.of(call))
                            .finishReason("tool_calls")
                            .build());
        }
    }
}
