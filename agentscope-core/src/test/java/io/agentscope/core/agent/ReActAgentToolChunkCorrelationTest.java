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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.accumulator.ReasoningContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ToolCallDeltaEvent;
import io.agentscope.core.event.ToolCallEndEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.Toolkit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

class ReActAgentToolChunkCorrelationTest {
    private static final String FIRST = "{\"value\":180}";
    private static final String SECOND = "{\"value\":42}";

    private static List<String> streamToolLifecycle(ScriptedModel model) {
        RecordingTools tools = new RecordingTools();
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(tools);
        ReActAgent agent = ReActAgent.builder().name("test").model(model).toolkit(toolkit).build();

        List<AgentEvent> events = agent.streamEvents(List.of()).collectList().block();
        assertNotNull(events);
        List<String> lifecycle = new ArrayList<>();
        String toolName = null;
        for (AgentEvent event : events) {
            if (event instanceof ToolCallStartEvent start) {
                toolName = start.getToolCallName();
                lifecycle.add("start:" + start.getToolCallId() + ":" + toolName);
            } else if (event instanceof ToolCallDeltaEvent delta) {
                assertEquals(toolName, delta.getToolCallName());
                lifecycle.add("delta:" + delta.getToolCallId() + ":" + delta.getDelta());
            } else if (event instanceof ToolCallEndEvent end) {
                lifecycle.add("end:" + end.getToolCallId());
            }
        }
        assertEquals(List.of(42, 180), tools.received.stream().sorted().toList());
        assertEquals(2, model.history.size());
        assertEquals(Map.of("value", 180), model.history.get(0).getInput());
        assertEquals(Map.of("value", 42), model.history.get(1).getInput());
        return lifecycle;
    }

    @Test
    void mixedChunkKeepsEventsExecutionAndHistoryOnTheSameTool() {
        List<String> lifecycle = streamToolLifecycle(new ScriptedModel(chunks()));
        assertEquals(
                List.of(
                        "start:a:record",
                        "delta:a:{\"value\":",
                        "delta:a:180}",
                        "end:a",
                        "start:b:record",
                        "delta:b:{\"value\":",
                        "delta:b:42}",
                        "end:b"),
                lifecycle);
    }

    @Test
    void sameChunkKeepsGeneratedIdsForBothTools() {
        ChatResponse chunk = response(tool(null, "record", FIRST), tool(null, "other", SECOND));
        ScriptedModel model = new ScriptedModel(List.of(chunk));
        List<String> lifecycle = streamToolLifecycle(model);

        String first = model.history.get(0).getId();
        String second = model.history.get(1).getId();
        assertNotEquals(first, second);
        assertEquals(
                List.of(
                        "start:" + first + ":record",
                        "delta:" + first + ":" + FIRST,
                        "end:" + first,
                        "start:" + second + ":other",
                        "delta:" + second + ":" + SECOND,
                        "end:" + second),
                lifecycle);
    }

    @Test
    void accumulatorEnrichesEachFragmentBeforeTheNextToolStarts() {
        ReasoningContext context = new ReasoningContext("test");
        List<ChatResponse> chunks = chunks();
        context.processChunk(chunks.get(0));
        List<Msg> mixed = context.processChunk(chunks.get(1));
        assertEquals("a", mixed.get(0).getFirstContentBlock(ToolUseBlock.class).getId());
        assertEquals("b", mixed.get(1).getFirstContentBlock(ToolUseBlock.class).getId());
        context.processChunk(chunks.get(2));
        List<ToolUseBlock> finalTools =
                context.buildFinalMessage().getContentBlocks(ToolUseBlock.class);
        assertEquals(FIRST, finalTools.get(0).getContent());
        assertEquals(SECOND, finalTools.get(1).getContent());
    }

    private static List<ChatResponse> chunks() {
        return List.of(
                response(tool("a", "record", "{\"value\":")),
                response(tool("", "__fragment__", "180}"), tool("b", "record", "{\"value\":")),
                response(tool("", "__fragment__", "42}")));
    }

    private static ToolUseBlock tool(String id, String name, String content) {
        return ToolUseBlock.builder().id(id).name(name).content(content).build();
    }

    private static ChatResponse response(ContentBlock... blocks) {
        return ChatResponse.builder().id("reply").content(List.of(blocks)).build();
    }

    public static class RecordingTools {
        final List<Integer> received = new CopyOnWriteArrayList<>();

        @Tool(name = "record", description = "Record a value")
        public String record(@ToolParam(name = "value", description = "Value") int value) {
            received.add(value);
            return Integer.toString(value);
        }

        @Tool(name = "other", description = "Record a value with a different tool")
        public String other(@ToolParam(name = "value", description = "Value") int value) {
            return record(value);
        }
    }

    private static class ScriptedModel extends ChatModelBase {
        private final List<ChatResponse> chunks;
        private int calls;
        private List<ToolUseBlock> history;

        ScriptedModel(List<ChatResponse> chunks) {
            this.chunks = chunks;
        }

        @Override
        public String getModelName() {
            return "scripted";
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            if (calls++ == 0) return Flux.fromIterable(chunks);
            history =
                    messages.stream()
                            .flatMap(msg -> msg.getContentBlocks(ToolUseBlock.class).stream())
                            .toList();
            return Flux.just(response(TextBlock.builder().text("done").build()));
        }
    }
}
