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

import static com.alibaba.cloud.ai.graph.agent.tools.ToolContextConstants.AGENT_CONFIG_CONTEXT_KEY;
import static com.alibaba.cloud.ai.graph.agent.tools.ToolContextConstants.AGENT_STATE_CONTEXT_KEY;
import static com.alibaba.cloud.ai.graph.agent.tools.ToolContextConstants.AGENT_TOOL_CALL_ID_CONTEXT_KEY;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.action.AsyncNodeActionWithConfig;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.action.NodePause;
import com.alibaba.cloud.ai.graph.agent.AgentTool;
import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ToolCall;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;

/** Suspends the native graph until the registered Durable executor settles a call. */
public final class DurableGraphTool implements AgentTool.Resumable {
    static final String REQUEST = "durable.tool";
    static final String RESULT = "durable.result";
    private final ToolDefinition definition;
    private final String executor;

    public DurableGraphTool(ToolDefinition definition, String executor) {
        this.definition = Objects.requireNonNull(definition);
        this.executor = DurableJson.text(executor, "executor");
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return definition;
    }

    @Override
    public String call(String input) {
        throw new IllegalStateException("A hosted SAA ToolContext is required");
    }

    @Override
    public String call(String input, ToolContext context) {
        var data = context.getContext();
        if (data.get(AgentTool.CONTINUATION_CONTEXT_KEY)
                instanceof AgentTool.Continuation continuation) {
            var value = result(continuation.feedback(), continuation.threadId());
            return value.isTextual() ? value.asText() : value.toString();
        }
        var config = (RunnableConfig) data.get(AGENT_CONFIG_CONTEXT_KEY);
        var state = (OverAllState) data.get(AGENT_STATE_CONTEXT_KEY);
        var key = (String) data.get(AGENT_TOOL_CALL_ID_CONTEXT_KEY);
        var pause =
                request(config, state, key, executor, definition.name(), DurableJson.parse(input));
        throw new AgentTool.Interrupted(pause.interruptionId().orElseThrow(), pause);
    }

    /** A standalone tool or a DelegationExecutor-backed child Turn, with no polling or blocked slot. */
    public static AsyncNodeActionWithConfig node(
            String name,
            String executor,
            Function<OverAllState, JsonNode> arguments,
            String outputKey) {
        return (state, config) -> {
            var id = identity(config, name);
            var feedback =
                    config.metadata(RunnableConfig.HUMAN_FEEDBACK_METADATA_KEY)
                            .filter(InterruptionMetadata.class::isInstance)
                            .map(InterruptionMetadata.class::cast)
                            .filter(value -> value.interruptionId().filter(id::equals).isPresent());
            if (feedback.isPresent()) {
                return CompletableFuture.completedFuture(
                        Map.of(
                                outputKey,
                                DurableJson.convert(result(feedback.get(), id), Object.class)));
            }
            var pause = request(config, state, name, executor, name, arguments.apply(state));
            return CompletableFuture.completedFuture(new NodePause(pause).withUpdates(Map.of()));
        };
    }

    private static String identity(RunnableConfig config, String key) {
        return "tool-" + DurableJson.hash(List.of(config.taskId().orElseThrow(), key));
    }

    private static InterruptionMetadata request(
            RunnableConfig config,
            OverAllState state,
            String key,
            String executor,
            String name,
            JsonNode arguments) {
        var id = identity(config, key);
        var call = new ToolCall(id, executor, name, arguments);
        return InterruptionMetadata.builder(name, state)
                .interruptionId(id)
                .addMetadata(REQUEST, DurableJson.value(call).toString())
                .build();
    }

    private static JsonNode result(InterruptionMetadata feedback, String id) {
        if (!id.equals(feedback.interruptionId().orElseThrow())) {
            throw new IllegalArgumentException("Tool continuation mismatch");
        }
        return DurableJson.parse((String) feedback.metadata(RESULT).orElseThrow());
    }
}
