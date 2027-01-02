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
package io.agentscope.examples.documentation2.streaming;

import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.event.ToolCallDeltaEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolResultState;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import reactor.core.publisher.Flux;
import reactor.core.publisher.SynchronousSink;

/** Builds a live text preview from a single agent invocation, including forwarded child events. */
public final class ReplySnapshotExample {
    private final Map<String, Preview> previews = new HashMap<>();

    private ReplySnapshotExample() {}

    /**
     * Replace the previous view for this source. The root source is null. The original result
     * is available only on the final snapshot, when the agent emits an {@link AgentResultEvent}.
     */
    public record Snapshot(
            String source, String text, String thinking, List<Tool> tools, Msg result) {}

    /** One tool call and its text output, in call order even when results arrive out of order. */
    public record Tool(
            String id, String name, String arguments, String output, ToolResultState state) {}

    /** Runs a local event sequence without a model or API key. */
    public static void main(String[] args) {
        Flux<AgentEvent> events =
                Flux.just(
                        new ThinkingBlockDeltaEvent("model", "thought", "Check the forecast"),
                        new ToolCallStartEvent("model", "call", "weather"),
                        new ToolCallDeltaEvent("model", "call", "weather", "{\"city\":\"Paris\"}"),
                        new ToolResultTextDeltaEvent("action", "call", "weather", "18°C"),
                        new ToolResultEndEvent(
                                "action", "call", "weather", ToolResultState.SUCCESS),
                        new TextBlockDeltaEvent("answer", "text", "Paris is "),
                        new TextBlockDeltaEvent("answer", "text", "18°C."),
                        new AgentResultEvent(new AssistantMessage("Paris is 18°C.")),
                        new AgentEndEvent("turn"));
        snapshots(events)
                .doOnNext(
                        view ->
                                System.out.printf(
                                        "[%s] %s %s%n",
                                        view.result() == null ? "preview" : "final",
                                        view.text(),
                                        view.tools()))
                .blockLast();
    }

    /** Subscribe once to the original stream. Each subscriber gets its own preview state. */
    public static Flux<Snapshot> snapshots(Flux<AgentEvent> events) {
        return events.transformDeferred(
                stream -> stream.handle(new ReplySnapshotExample()::onEvent));
    }

    private void onEvent(AgentEvent event, SynchronousSink<Snapshot> sink) {
        String source = event.getSource();
        if (event instanceof AgentEndEvent) {
            previews.remove(source);
            return;
        }
        Preview preview = previews.computeIfAbsent(source, ignored -> new Preview());
        Msg result = null;
        if (event instanceof TextBlockDeltaEvent e) {
            preview.text
                    .computeIfAbsent(
                            new Block(e.getReplyId(), e.getBlockId()),
                            ignored -> new StringBuilder())
                    .append(e.getDelta());
        } else if (event instanceof ThinkingBlockDeltaEvent e) {
            preview.thinking
                    .computeIfAbsent(
                            new Block(e.getReplyId(), e.getBlockId()),
                            ignored -> new StringBuilder())
                    .append(e.getDelta());
        } else if (event instanceof ToolCallStartEvent e) {
            preview.tool(e.getToolCallId(), e.getToolCallName());
        } else if (event instanceof ToolCallDeltaEvent e) {
            preview.tool(e.getToolCallId(), e.getToolCallName()).arguments.append(e.getDelta());
        } else if (event instanceof ToolResultTextDeltaEvent e) {
            preview.tool(e.getToolCallId(), e.getToolCallName()).output.append(e.getDelta());
        } else if (event instanceof ToolResultEndEvent e) {
            preview.tool(e.getToolCallId(), e.getToolCallName()).state = e.getState();
        } else if (event instanceof AgentResultEvent e) {
            // The final message can differ from the streamed preview. Never append it as a delta.
            result = e.getResult();
        } else {
            return;
        }
        sink.next(
                new Snapshot(
                        source,
                        result == null
                                ? String.join("\n", preview.text.values())
                                : result.getTextContent(),
                        String.join("\n", preview.thinking.values()),
                        preview.tools.values().stream().map(ToolBuffer::snapshot).toList(),
                        result));
    }

    private record Block(String replyId, String blockId) {}

    private static final class Preview {
        final Map<Block, StringBuilder> text = new LinkedHashMap<>();
        final Map<Block, StringBuilder> thinking = new LinkedHashMap<>();
        final Map<String, ToolBuffer> tools = new LinkedHashMap<>();

        // The model and the tool execution can have different reply IDs.
        ToolBuffer tool(String id, String name) {
            return tools.computeIfAbsent(id, ignored -> new ToolBuffer(id, name));
        }
    }

    private static final class ToolBuffer {
        final String id;
        final String name;
        final StringBuilder arguments = new StringBuilder();
        final StringBuilder output = new StringBuilder();
        ToolResultState state = ToolResultState.RUNNING;

        ToolBuffer(String id, String name) {
            this.id = id;
            this.name = name;
        }

        Tool snapshot() {
            return new Tool(id, name, arguments.toString(), output.toString(), state);
        }
    }
}
