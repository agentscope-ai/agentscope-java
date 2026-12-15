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

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata.ToolFeedback;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata.ToolFeedback.FeedbackResult;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.EventInput;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.Frame;
import io.agentscope.durable.DurableTypes.ToolCall;
import io.agentscope.durable.DurableTypes.WaitCondition;
import io.agentscope.durable.HarnessAdapter;
import io.agentscope.durable.HarnessContext;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;

/** Each invocation compiles the graph definition with an isolated, fenced checkpoint saver. */
public final class SpringAIAlibabaAdapter implements HarnessAdapter {
    private final StateGraph graph;
    private final Function<JsonNode, Map<String, Object>> input;
    private final Function<OverAllState, Object> output;
    private final boolean managedTools;

    private SpringAIAlibabaAdapter(
            StateGraph graph,
            Function<JsonNode, Map<String, Object>> input,
            Function<OverAllState, Object> output,
            boolean managedTools) {
        this.graph = Objects.requireNonNull(graph);
        this.input = Objects.requireNonNull(input);
        this.output = Objects.requireNonNull(output);
        this.managedTools = managedTools;
    }

    public static SpringAIAlibabaAdapter forGraph(StateGraph graph) {
        return forGraph(
                graph,
                value -> Map.of("input", text(value)),
                state -> state.value("output").orElseThrow());
    }

    public static SpringAIAlibabaAdapter forGraph(
            StateGraph graph,
            Function<JsonNode, Map<String, Object>> input,
            Function<OverAllState, Object> output) {
        return new SpringAIAlibabaAdapter(graph, input, output, false);
    }

    public static SpringAIAlibabaAdapter forAgent(ReactAgent agent) {
        return forGraph(
                agent.getStateGraph(),
                value -> {
                    String text = text(value);
                    return Map.of("input", text, "messages", List.of(new UserMessage(text)));
                },
                state -> {
                    var messages = state.<List<?>>value("messages").orElseThrow();
                    return ((AssistantMessage) messages.get(messages.size() - 1)).getText();
                });
    }

    /** Use when every effectful tool is a DurableGraphTool. Ordinary callbacks remain node-local. */
    public SpringAIAlibabaAdapter withDurableTools() {
        return new SpringAIAlibabaAdapter(graph, input, output, true);
    }

    private static String text(JsonNode value) {
        return StreamSupport.stream(value.required("content").spliterator(), false)
                .map(part -> part.required("text").asText())
                .collect(Collectors.joining("\n"));
    }

    @Override
    public Capabilities capabilities() {
        return new Capabilities(
                "saa-v1",
                managedTools ? RecoveryBoundary.TOOL_BOUNDARY : RecoveryBoundary.CHECKPOINT,
                EventDelivery.COMPLETED,
                managedTools,
                List.of("text"));
    }

    @Override
    public void execute(HarnessContext context) throws Exception {
        var frame = context.initialFrame();
        var saver = new GraphCheckpoints(context, graph.getStateSerializer());
        var compile =
                CompileConfig.builder()
                        .taskCheckpoints(true)
                        .saverConfig(SaverConfig.builder().register(saver).build())
                        .build();
        var compiled = graph.compile(compile);
        if (compiled.hasCompiledSubgraphs()) {
            throw new IllegalArgumentException(
                    "Use inline StateGraph definitions with one checkpoint owner");
        }
        var config = RunnableConfig.builder().threadId(frame.turn().turnId()).build();
        var checkpoint = saver.get(config);
        if (checkpoint.isPresent() && StateGraph.END.equals(checkpoint.get().getNextNodeId())) {
            saver.finish(result(compiled.getState(config).state()));
            return;
        }
        if (checkpoint.isPresent()) {
            var pause = compiled.getPendingInterruption(config);
            if (pause.isPresent()) {
                var selected = first(pause.get());
                if (saver.pending() == null) {
                    suspend(frame, saver, selected);
                    return;
                }
                var resumed = resume(frame, saver, selected, config);
                if (resumed.isEmpty()) return;
                config = resumed.get();
            } else {
                config = config.withResume();
            }
        }
        var inputs = checkpoint.isEmpty() ? input.apply(frame.input()) : Map.<String, Object>of();
        var last = compiled.invokeAndGetOutput(inputs, config).orElseThrow();
        if (last instanceof InterruptionMetadata pause) {
            suspend(frame, saver, first(pause));
        } else {
            saver.finish(result(last.state()));
        }
    }

    private JsonNode result(OverAllState state) {
        return DurableJson.value(Objects.requireNonNull(output.apply(state), "Graph output"));
    }

    private static InterruptionMetadata first(InterruptionMetadata pause) {
        return pause.pendingInterruptions().isEmpty()
                ? pause
                : first(pause.pendingInterruptions().get(0));
    }

    private void suspend(Frame frame, GraphCheckpoints saver, InterruptionMetadata pause) {
        var id =
                pause.interruptionId()
                        .orElseThrow(
                                () -> new IllegalArgumentException("Provide an interruption ID"));
        var request = pause.metadata(DurableGraphTool.REQUEST);
        if (request.isPresent()) {
            if (!managedTools)
                throw new IllegalStateException("Register withDurableTools() for external calls");
            var call =
                    DurableJson.convert(DurableJson.parse((String) request.get()), ToolCall.class);
            if (!call.callId().equals(id))
                throw new IllegalArgumentException("Mismatched tool call");
            saver.pause(id, null, List.of(call), List.of());
            return;
        }
        if (pause.toolFeedbacks().isEmpty()) {
            saver.pause(id, new WaitCondition("x.graph." + id, 0), List.of(), List.of());
            return;
        }
        var interaction = interaction(frame, id);
        var key = "interaction:" + interaction;
        var call = pause.toolFeedbacks().get(0);
        var data =
                DurableJson.value(
                        Map.of(
                                "id",
                                interaction,
                                "requestId",
                                interaction,
                                "turnId",
                                frame.turn().turnId(),
                                "key",
                                key,
                                "kind",
                                "confirmation",
                                "status",
                                "pending",
                                "automatic",
                                false,
                                "call",
                                Map.of(
                                        "name",
                                        call.getName(),
                                        "arguments",
                                        DurableJson.parse(call.getArguments()))));
        if (pause.toolFeedbacks().size() != 1) {
            throw new IllegalArgumentException("Each confirmation must identify one tool call");
        }
        saver.pause(
                id,
                new WaitCondition(key, 0),
                List.of(),
                List.of(new EventInput(interaction, "interaction.requested", data)));
    }

    private static String interaction(Frame frame, String id) {
        return "saa-" + DurableJson.hash(List.of(frame.turn().turnId(), id));
    }

    private static Optional<RunnableConfig> resume(
            Frame frame,
            GraphCheckpoints saver,
            InterruptionMetadata pause,
            RunnableConfig config) {
        String id = pause.interruptionId().orElseThrow();
        if (!id.equals(saver.pending()))
            throw new IllegalStateException("Stale graph interruption");
        var feedback = InterruptionMetadata.builder(pause);
        if (pause.metadata(DurableGraphTool.REQUEST).isPresent()) {
            var tool =
                    frame.tools().stream()
                            .filter(t -> t.request().call().callId().equals(id) && !t.applied())
                            .findFirst()
                            .orElseThrow();
            var result = tool.result();
            if (!result.state().terminal()) throw new IllegalStateException("Unsettled graph tool");
            saver.acknowledge(null, tool.request().executionId());
            if (result.state() != ExecutionState.SUCCEEDED) {
                saver.fail(
                        "Graph tool "
                                + id
                                + " ended with "
                                + result.state()
                                + " "
                                + result.error());
                return Optional.empty();
            }
            feedback.addMetadata(DurableGraphTool.RESULT, result.result().toString());
        } else {
            boolean approval = !pause.toolFeedbacks().isEmpty();
            var key = approval ? "interaction:" + interaction(frame, id) : "x.graph." + id;
            var signal =
                    frame.signals().stream()
                            .filter(s -> key.equals(s.key()))
                            .findFirst()
                            .orElseThrow();
            if (approval) {
                var decision =
                        signal.value().asBoolean()
                                ? FeedbackResult.APPROVED
                                : FeedbackResult.REJECTED;
                feedback.addToolFeedback(
                        ToolFeedback.builder(pause.toolFeedbacks().get(0))
                                .result(decision)
                                .build());
            } else {
                feedback.addMetadata("response", signal.value().toString());
            }
            saver.acknowledge(signal.id(), null);
        }
        return Optional.of(
                RunnableConfig.builder(config).addHumanFeedback(feedback.build()).build());
    }
}
