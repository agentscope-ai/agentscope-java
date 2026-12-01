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
package io.agentscope.durable.agentscope;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.tool.ToolCallOffload;
import io.agentscope.harness.agent.middleware.BackgroundToolOptions;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.function.Function;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Presents execution options without replacing a routed tool's permission checks or schema. */
final class RoutedBackgroundTools implements MiddlewareBase {
    static final String WAKE_METADATA = "agentscope.durable.backgroundToolWake";

    private final Set<String> tools;
    private final boolean allowWakeups;

    RoutedBackgroundTools(Set<String> tools, boolean allowWakeups) {
        this.tools = tools;
        this.allowWakeups = allowWakeups;
    }

    @Override
    public Set<ExtensionPoint> activePoints() {
        return EnumSet.of(ExtensionPoint.ON_MODEL_CALL, ExtensionPoint.ON_ACTING);
    }

    private boolean routed(Agent agent, String name, RuntimeContext context) {
        if (!tools.contains(name) || !(agent instanceof ReActAgent react)) return false;
        var toolkit = react.getToolkit();
        return toolkit.getTool(name)
                == toolkit.getTool(name, context == null ? null : context.getToolRequestConfig());
    }

    @Override
    public Flux<AgentEvent> onModelCall(
            Agent agent,
            RuntimeContext context,
            ModelCallInput input,
            Function<ModelCallInput, Flux<AgentEvent>> next) {
        var schemas =
                input.tools().stream()
                        .map(
                                tool ->
                                        routed(agent, tool.getName(), context)
                                                ? BackgroundToolOptions.schema(tool)
                                                : tool)
                        .toList();
        return next.apply(
                new ModelCallInput(input.messages(), schemas, input.options(), input.model()));
    }

    @Override
    public Flux<AgentEvent> onActing(
            Agent agent,
            RuntimeContext context,
            ActingInput input,
            Function<ActingInput, Flux<AgentEvent>> next) {
        var invalid = new LinkedHashMap<ToolCallOffload.Key, ToolCallOffload>();
        var calls =
                input.toolCalls().stream()
                        .map(call -> prepare(agent, context, call, invalid))
                        .toList();
        return next.apply(new ActingInput(calls))
                .contextWrite(reactor -> reactor.putAllMap(invalid));
    }

    private ToolUseBlock prepare(
            Agent agent,
            RuntimeContext context,
            ToolUseBlock call,
            LinkedHashMap<ToolCallOffload.Key, ToolCallOffload> invalid) {
        if (!routed(agent, call.getName(), context)
                || !BackgroundToolOptions.specified(call.getInput())) return call;
        var metadata = new LinkedHashMap<>(call.getMetadata());
        boolean valid = BackgroundToolOptions.valid(call.getInput());
        if (valid && Boolean.TRUE.equals(call.getInput().get("background"))) {
            metadata.put(
                    WAKE_METADATA,
                    allowWakeups
                            && !Boolean.FALSE.equals(call.getInput().get("wake_on_completion")));
        }
        var clean = BackgroundToolOptions.businessCall(call, metadata);
        if (!valid)
            invalid.put(
                    new ToolCallOffload.Key(clean),
                    ignored ->
                            Mono.just(
                                    ToolResultBlock.error(
                                            "background and wake_on_completion must be booleans")));
        return clean;
    }
}
