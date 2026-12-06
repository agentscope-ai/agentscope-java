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
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.testing.HarnessQuiescence;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;

/**
 * Request-tail contract: framework runtime state rides the leading SYSTEM message, and a request
 * that follows a tool result ends with that tool result. A synthetic user message in that position
 * can be read as a new user turn.
 */
@HarnessQuiescence
class HarnessAgentRequestTailTest {

    @TempDir Path workspace;

    /** Plays the given tool calls, then ends the turn with text. Records every model input. */
    static final class ScriptedModel implements Model {
        private final List<Map<String, Object>> calls;
        private final List<List<Msg>> inputs = new CopyOnWriteArrayList<>();

        ScriptedModel(List<Map<String, Object>> calls) {
            this.calls = calls;
        }

        @Override
        public String getModelName() {
            return "scripted-model";
        }

        List<List<Msg>> inputs() {
            return inputs;
        }

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            inputs.add(List.copyOf(messages));
            int step = inputs.size() - 1;
            if (step >= calls.size()) {
                return Flux.just(
                        new ChatResponse(
                                "scripted-" + step,
                                List.of(TextBlock.builder().text("done").build()),
                                null,
                                Map.of(),
                                "stop"));
            }
            Map<String, Object> call = calls.get(step);
            @SuppressWarnings("unchecked")
            Map<String, Object> input = (Map<String, Object>) call.get("input");
            // The tool validator reads the raw argument string, not only the parsed input.
            ToolUseBlock use =
                    ToolUseBlock.builder()
                            .id("scripted-call-" + step)
                            .name((String) call.get("name"))
                            .input(input)
                            .content(JsonUtils.getJsonCodec().toJson(input))
                            .build();
            return Flux.just(
                    new ChatResponse("scripted-" + step, List.of(use), null, Map.of(), "tool_use"));
        }
    }

    /** No-op tool so the scripted model produces a real tool result. */
    static final class EchoTool {
        @Tool(name = "request_tail_echo", description = "Echo text back")
        public String echo(@ToolParam(name = "text", description = "Text to echo") String text) {
            return "echo: " + text;
        }
    }

    @Test
    void subagentsEnabled_catalogRidesSystemHeadAndToolResultEndsRequest() throws Exception {
        List<List<Msg>> inputs = runToolLoop(true);

        assertEquals(2, inputs.size());
        List<Msg> afterTool = inputs.get(1);
        Msg system = afterTool.get(0);
        assertEquals(MsgRole.SYSTEM, system.getRole());
        assertTrue(system.getTextContent().contains("### Available agent ids"));
        assertTrue(
                system.getTextContent().endsWith("</RUNTIME_STATE>"),
                "volatile state merges last so the instruction prefix stays cacheable");
        assertEndsWithToolResult(afterTool);
    }

    @Test
    void subagentsDisabled_sessionFactsRideSystemHeadAndToolResultEndsRequest() throws Exception {
        List<List<Msg>> inputs = runToolLoop(false);

        assertEquals(2, inputs.size());
        List<Msg> afterTool = inputs.get(1);
        Msg system = afterTool.get(0);
        assertEquals(MsgRole.SYSTEM, system.getRole());
        assertTrue(system.getTextContent().contains("Today's date"));
        assertFalse(system.getTextContent().contains("Available agent ids"));
        assertEndsWithToolResult(afterTool);
    }

    /** One user turn in which the model calls a tool, then answers. */
    private List<List<Msg>> runToolLoop(boolean subagents) throws Exception {
        Files.createDirectories(workspace);
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new EchoTool());
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                Map.<String, Object>of(
                                        "name",
                                        "request_tail_echo",
                                        "input",
                                        Map.of("text", "fetch ok"))));
        HarnessAgent.Builder builder =
                HarnessAgent.builder()
                        .name("request-tail")
                        .sysPrompt("Help with the build.")
                        .model(model)
                        .toolkit(toolkit)
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .journalEnabled(false)
                        .stateStore(new InMemoryAgentStateStore())
                        .disableMemoryHooks()
                        .disableCompaction();
        if (!subagents) {
            builder.disableSubagents();
        }
        try (HarnessAgent agent = builder.build()) {
            agent.call(
                            Msg.builder().role(MsgRole.USER).textContent("compare days").build(),
                            RuntimeContext.builder().sessionId("request-tail").build())
                    .block(Duration.ofSeconds(20));
        }
        return model.inputs();
    }

    private static void assertEndsWithToolResult(List<Msg> messages) {
        assertTrue(
                messages.stream().anyMatch(msg -> msg.getRole() == MsgRole.TOOL),
                "the request must contain a tool result");
        assertEquals(
                MsgRole.TOOL,
                messages.get(messages.size() - 1).getRole(),
                "framework state must not trail the tool result as a synthetic user message");
    }
}
