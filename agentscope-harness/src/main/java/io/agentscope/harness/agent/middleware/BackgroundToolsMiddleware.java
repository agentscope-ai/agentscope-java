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
package io.agentscope.harness.agent.middleware;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallOffload;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.harness.agent.bus.AsyncToolRecord;
import io.agentscope.harness.agent.bus.AsyncToolRegistry;
import io.agentscope.harness.agent.bus.MessageBus;
import io.agentscope.harness.agent.subagent.task.TaskRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Exposes per-call background execution only for tools explicitly selected by the application. */
public final class BackgroundToolsMiddleware implements HarnessRuntimeMiddleware {
    private static final Logger log = LoggerFactory.getLogger(BackgroundToolsMiddleware.class);
    private final Map<String, AgentTool> tools = new LinkedHashMap<>();
    private final Toolkit toolkit;
    private final MessageBus bus;
    private final AsyncToolRegistry registry;
    private final String agentId;
    private final boolean allowWakeups;

    public BackgroundToolsMiddleware(
            Set<String> names,
            Toolkit toolkit,
            MessageBus bus,
            AsyncToolRegistry registry,
            String agentId,
            boolean allowWakeups) {
        this.toolkit = toolkit;
        this.bus = Objects.requireNonNull(bus, "Background tools require a message bus");
        this.registry =
                Objects.requireNonNull(registry, "Background tools require an async tool registry");
        this.agentId = agentId;
        this.allowWakeups = allowWakeups;
        for (String name : names) {
            AgentTool tool = toolkit.getTool(name);
            if (tool == null
                    || tool.isReturnDirect()
                    || tool.isSystem()
                    || (tool instanceof ToolBase base
                            && (base.isExternalTool()
                                    || base.isStateInjected()
                                    || !base.isConcurrencySafe()))) {
                throw new IllegalArgumentException(
                        "Background tools must be registered local, concurrency-safe tools without"
                                + " injected state or direct returns: "
                                + name);
            }
            BackgroundToolOptions.parameters(tool.getParameters(), tool.getStrict());
            tools.put(name, tool);
        }
    }

    @Override
    public Set<ExtensionPoint> activePoints() {
        return EnumSet.of(ExtensionPoint.ON_MODEL_CALL, ExtensionPoint.ON_ACTING);
    }

    private boolean enabled(String name, RuntimeContext context) {
        AgentTool selected = tools.get(name);
        return selected != null
                && selected
                        == toolkit.getTool(
                                name, context == null ? null : context.getToolRequestConfig());
    }

    @Override
    public Flux<AgentEvent> onModelCall(
            Agent agent,
            RuntimeContext context,
            ModelCallInput input,
            Function<ModelCallInput, Flux<AgentEvent>> next) {
        List<ToolSchema> schemas =
                input.tools().stream()
                        .map(
                                schema ->
                                        enabled(schema.getName(), context)
                                                ? BackgroundToolOptions.schema(schema)
                                                : schema)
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
        var calls = new ArrayList<ToolUseBlock>(input.toolCalls().size());
        var dispatch = new LinkedHashMap<ToolCallOffload.Key, ToolCallOffload>();
        for (var call : input.toolCalls()) {
            if (!enabled(call.getName(), context)
                    || !BackgroundToolOptions.specified(call.getInput())) {
                calls.add(call);
                continue;
            }
            var clean = BackgroundToolOptions.businessCall(call, call.getMetadata());
            calls.add(clean);
            var key = new ToolCallOffload.Key(clean);
            if (!BackgroundToolOptions.valid(call.getInput())) {
                dispatch.put(
                        key,
                        ignored ->
                                Mono.just(
                                        ToolResultBlock.error(
                                                "background and wake_on_completion must be"
                                                        + " booleans")));
            } else if (Boolean.TRUE.equals(call.getInput().get("background"))) {
                boolean wake = !Boolean.FALSE.equals(call.getInput().get("wake_on_completion"));
                dispatch.put(key, execution -> submit(context, clean, wake, execution));
            }
        }
        return next.apply(new ActingInput(calls)).contextWrite(ctx -> ctx.putAllMap(dispatch));
    }

    private Mono<ToolResultBlock> submit(
            RuntimeContext ctx, ToolUseBlock call, boolean wake, Mono<ToolResultBlock> execution) {
        if (ctx == null || ctx.getSessionId() == null || ctx.getSessionId().isBlank()) {
            return Mono.just(
                    ToolResultBlock.error("Background execution requires a parent session"));
        }
        String id = UUID.randomUUID().toString();
        String session = ctx.getSessionId();
        boolean wakeParent =
                allowWakeups
                        && wake
                        && !Boolean.TRUE.equals(
                                ctx.get(TaskRepository.SUPPRESS_COMPLETION_CALLBACK));
        var record =
                new AsyncToolRecord(
                        id,
                        session,
                        call.getName(),
                        call.getId(),
                        AsyncToolRecord.RUNNING,
                        Instant.now());
        Mono<Void> register = Mono.defer(() -> registry.register(record));
        return register.then(
                        Mono.deferContextual(
                                reactorContext -> {
                                    execution
                                            .switchIfEmpty(
                                                    Mono.just(
                                                            ToolResultBlock.error(
                                                                    "No tool result")))
                                            .onErrorResume(
                                                    Exception.class,
                                                    error ->
                                                            Mono.just(
                                                                    ToolResultBlock.error(
                                                                            Objects.toString(
                                                                                    error
                                                                                            .getMessage(),
                                                                                    error.getClass()
                                                                                            .getSimpleName()))))
                                            .flatMap(
                                                    result ->
                                                            finish(
                                                                    ctx.getUserId(),
                                                                    record,
                                                                    result,
                                                                    wakeParent))
                                            .contextWrite(reactorContext)
                                            .subscribeOn(Schedulers.boundedElastic())
                                            .subscribe(
                                                    ignored -> {},
                                                    error ->
                                                            log.warn(
                                                                    "Background tool completion"
                                                                            + " failed taskId={}"
                                                                            + " sessionId={}",
                                                                    id,
                                                                    session,
                                                                    error));
                                    log.debug(
                                            "Background tool accepted taskId={} sessionId={}"
                                                    + " tool={}",
                                            id,
                                            session,
                                            call.getName());
                                    return Mono.just(
                                            ToolResultBlock.success(
                                                    "status: accepted\ntask_id: " + id));
                                }))
                .subscribeOn(Schedulers.boundedElastic());
    }

    private Mono<Void> finish(
            String userId, AsyncToolRecord record, ToolResultBlock result, boolean wakeParent) {
        String output = JsonUtils.getJsonCodec().toJson(result.getOutput());
        String hint =
                "<system-reminder>Background tool "
                        + record.toolName()
                        + " (task_id: "
                        + record.id()
                        + ") finished with "
                        + result.getState().getValue()
                        + ".\n\nResult:\n"
                        + output
                        + "</system-reminder>";
        Map<String, Object> payload =
                Map.of("type", "hint", "id", record.id(), "source", "tool_output", "hint", hint);
        Mono<Void> status =
                result.getState() == ToolResultState.SUCCESS
                        ? registry.complete(record.id(), output)
                        : registry.fail(record.id(), output);
        return bus.backgroundCompletion(
                        userId == null ? "" : userId,
                        record.sessionId(),
                        agentId,
                        record.id(),
                        payload,
                        wakeParent)
                .then(status)
                .doOnSuccess(
                        ignored ->
                                log.debug(
                                        "Background tool settled taskId={} status={}",
                                        record.id(),
                                        result.getState()));
    }
}
