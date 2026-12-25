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
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultStartEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.tool.ToolResultMessageBuilder;
import io.agentscope.harness.agent.bus.AsyncToolRecord;
import io.agentscope.harness.agent.bus.AsyncToolRegistry;
import io.agentscope.harness.agent.bus.MessageBus;
import io.agentscope.harness.agent.subagent.task.TaskRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Middleware that offloads long-running tool calls to background execution.
 *
 * <p>When the acting phase exceeds the configured timeout:
 * <ol>
 *   <li>The underlying tool execution continues in the background (never cancelled)</li>
 *   <li>A placeholder {@link ToolResultBlock} is written to agent context so the LLM can
 *       continue reasoning</li>
 *   <li>When the background execution completes, the real result is pushed to the session's
 *       inbox as a {@code HintBlock} and a wakeup is enqueued</li>
 * </ol>
 *
 * <p>The {@link InboxMiddleware} drains the inbox on the next reasoning step, making the
 * real result available to the LLM.
 */
public class AsyncToolMiddleware implements HarnessRuntimeMiddleware {
    private static final Pattern SUBAGENT_RECEIPT =
            Pattern.compile("(?m)^status: (?:accepted|timeout_promoted)\\Rtask_id: \\S+$");

    private static final Logger log = LoggerFactory.getLogger(AsyncToolMiddleware.class);

    private static final String PLACEHOLDER_TEMPLATE =
            "<system-reminder>Tool '%s' is running in background (id=%s) for over %ds. "
                    + "You will be notified automatically when it finishes, so DO NOT poll, "
                    + "query, or wait for the result yourself. You have two options:\n"
                    + "1. Continue with other independent tasks;\n"
                    + "2. If nothing else to do, give a text reply without calling any tool."
                    + "</system-reminder>";

    private final MessageBus messageBus;
    private final Duration offloadTimeout;
    private final AsyncToolRegistry asyncToolRegistry;
    private final ToolResultEvictionMiddleware resultEviction;

    public AsyncToolMiddleware(MessageBus messageBus, Duration offloadTimeout) {
        this(messageBus, offloadTimeout, null);
    }

    public AsyncToolMiddleware(
            MessageBus messageBus, Duration offloadTimeout, AsyncToolRegistry asyncToolRegistry) {
        this(messageBus, offloadTimeout, asyncToolRegistry, null);
    }

    /**
     * Uses the configured result eviction policy before publishing background completion hints.
     * A null policy preserves inline delivery, including when eviction is disabled on Harness.
     *
     * @param messageBus session notification bus
     * @param offloadTimeout time before tool execution moves to the background
     * @param asyncToolRegistry optional execution status registry
     * @param resultEviction optional shared tool-result offloading policy
     */
    public AsyncToolMiddleware(
            MessageBus messageBus,
            Duration offloadTimeout,
            AsyncToolRegistry asyncToolRegistry,
            ToolResultEvictionMiddleware resultEviction) {
        this.messageBus = messageBus;
        this.offloadTimeout = offloadTimeout;
        this.asyncToolRegistry = asyncToolRegistry;
        this.resultEviction = resultEviction;
    }

    /** Narrow declaration: subclasses overriding more hooks must extend this set. */
    @Override
    public Set<ExtensionPoint> activePoints() {
        return EnumSet.of(ExtensionPoint.ON_ACTING);
    }

    @Override
    public Flux<AgentEvent> onActing(
            Agent agent,
            RuntimeContext ctx,
            ActingInput input,
            Function<ActingInput, Flux<AgentEvent>> next) {

        return Flux.create(
                sink -> {
                    AtomicBoolean completed = new AtomicBoolean(false);
                    AtomicBoolean timedOut = new AtomicBoolean(false);
                    // Reactive onNext/onComplete signals are serialized. Retain the streamed
                    // prefix only for archiving; without eviction, keep just the background suffix.
                    List<AgentEvent> backgroundBuffer = new ArrayList<>();

                    Disposable sub =
                            next.apply(input)
                                    .subscribe(
                                            event -> {
                                                boolean background = timedOut.get();
                                                if (event instanceof ToolResultTextDeltaEvent
                                                        && (resultEviction != null || background)) {
                                                    backgroundBuffer.add(event);
                                                }
                                                if (!background) {
                                                    sink.next(event);
                                                }
                                            },
                                            error -> {
                                                if (!timedOut.get()) {
                                                    sink.error(error);
                                                } else {
                                                    log.warn(
                                                            "Background tool execution failed"
                                                                    + " after timeout",
                                                            error);
                                                    if (asyncToolRegistry != null) {
                                                        String errMsg =
                                                                error.getMessage() != null
                                                                        ? error.getMessage()
                                                                        : error.getClass()
                                                                                .getSimpleName();
                                                        for (ToolUseBlock tc : input.toolCalls()) {
                                                            asyncToolRegistry
                                                                    .fail(tc.getId(), errMsg)
                                                                    .subscribe();
                                                        }
                                                    }
                                                }
                                            },
                                            () -> {
                                                if (completed.compareAndSet(false, true)) {
                                                    if (!timedOut.get()) {
                                                        sink.complete();
                                                    } else {
                                                        deliverBackgroundResultAsync(
                                                                backgroundBuffer,
                                                                input.toolCalls(),
                                                                agent,
                                                                ctx);
                                                    }
                                                }
                                            });

                    Disposable timer =
                            Schedulers.parallel()
                                    .schedule(
                                            () -> {
                                                if (!completed.get()
                                                        && timedOut.compareAndSet(false, true)) {
                                                    log.info(
                                                            "Tool execution timed out after {}s,"
                                                                    + " offloading to background:"
                                                                    + " session={}",
                                                            offloadTimeout.getSeconds(),
                                                            ctx != null
                                                                    ? ctx.getSessionId()
                                                                    : "null");
                                                    emitPlaceholderAndComplete(
                                                            sink, input.toolCalls(), agent, ctx);
                                                }
                                            },
                                            offloadTimeout.toMillis(),
                                            TimeUnit.MILLISECONDS);

                    sink.onDispose(
                            () -> {
                                timer.dispose();
                                if (!timedOut.get()) {
                                    sub.dispose();
                                }
                            });
                },
                FluxSink.OverflowStrategy.BUFFER);
    }

    private void emitPlaceholderAndComplete(
            FluxSink<AgentEvent> sink,
            List<ToolUseBlock> toolCalls,
            Agent agent,
            RuntimeContext ctx) {
        String replyId = UUID.randomUUID().toString().replace("-", "");
        AgentState state = RuntimeContext.resolveAgentState(ctx, agent);

        String sessionId = ctx != null ? ctx.getSessionId() : null;
        for (ToolUseBlock toolCall : toolCalls) {
            if (asyncToolRegistry != null && sessionId != null) {
                asyncToolRegistry
                        .register(
                                new AsyncToolRecord(
                                        toolCall.getId(),
                                        sessionId,
                                        toolCall.getName(),
                                        toolCall.getId(),
                                        AsyncToolRecord.RUNNING,
                                        Instant.now()))
                        .subscribe();
            }

            String placeholderText =
                    String.format(
                            PLACEHOLDER_TEMPLATE,
                            toolCall.getName(),
                            toolCall.getId(),
                            offloadTimeout.getSeconds());

            ToolResultBlock placeholder =
                    ToolResultBlock.text(placeholderText)
                            .withIdAndName(toolCall.getId(), toolCall.getName());

            if (state != null) {
                Msg resultMsg =
                        ToolResultMessageBuilder.buildToolResultMsg(
                                placeholder, toolCall, agent.getName());
                state.contextMutable().add(resultMsg);
            }

            sink.next(new ToolResultStartEvent(replyId, toolCall.getId(), toolCall.getName()));
            sink.next(
                    new ToolResultTextDeltaEvent(
                            replyId, toolCall.getId(), toolCall.getName(), placeholderText));
            sink.next(
                    new ToolResultEndEvent(
                            replyId,
                            toolCall.getId(),
                            toolCall.getName(),
                            ToolResultState.SUCCESS));
        }
        sink.complete();
    }

    private void deliverBackgroundResultAsync(
            List<AgentEvent> events, List<ToolUseBlock> calls, Agent agent, RuntimeContext ctx) {
        if (resultEviction == null) {
            deliverBackgroundResult(events, calls, agent, ctx);
            return;
        }
        // Filesystem backends may block; the tool's completion can arrive on an event loop.
        Mono.fromRunnable(() -> deliverBackgroundResult(events, calls, agent, ctx))
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe(
                        unused -> {},
                        error -> log.warn("Failed to deliver background tool result", error));
    }

    void deliverBackgroundResult(
            List<AgentEvent> backgroundBuffer,
            List<ToolUseBlock> toolCalls,
            Agent agent,
            RuntimeContext ctx) {
        String sessionId = ctx != null ? ctx.getSessionId() : null;
        if (sessionId == null) {
            log.warn("Cannot deliver background tool result: no sessionId in RuntimeContext");
            return;
        }

        StringBuilder resultText = new StringBuilder();
        Map<String, StringBuilder> resultsByCall = new HashMap<>();
        for (AgentEvent event : backgroundBuffer) {
            if (event instanceof ToolResultTextDeltaEvent delta) {
                resultText.append(delta.getDelta());
                resultsByCall
                        .computeIfAbsent(
                                resultCallId(delta, toolCalls), ignored -> new StringBuilder())
                        .append(delta.getDelta());
            }
        }

        String toolNames =
                toolCalls.stream()
                        .map(ToolUseBlock::getName)
                        .reduce((a, b) -> a + ", " + b)
                        .orElse("unknown");

        if (asyncToolRegistry != null) {
            String resultStr = resultText.length() > 0 ? resultText.toString() : "(no output)";
            for (ToolUseBlock tc : toolCalls) {
                asyncToolRegistry.complete(tc.getId(), resultStr).subscribe();
            }
        }

        boolean subagentsOnly =
                !toolCalls.isEmpty()
                        && toolCalls.stream().allMatch(AsyncToolMiddleware::isSubagentCall);
        if (subagentsOnly
                && Boolean.TRUE.equals(ctx.get(TaskRepository.SUPPRESS_COMPLETION_CALLBACK))) {
            return;
        }
        String hintContent =
                String.format(
                        "<system-reminder>Tool '%s' running in background has completed.\n\n"
                                + "Result:\n\n%s</system-reminder>",
                        toolNames,
                        completionText(backgroundBuffer, toolCalls, resultsByCall, agent, ctx));
        String hintId = UUID.randomUUID().toString().replace("-", "");
        Map<String, Object> hintPayload =
                Map.of("type", "hint", "id", hintId, "hint", hintContent, "source", "tool_output");
        messageBus.inboxPush(sessionId, hintPayload).subscribe();
        if (subagentsOnly
                && toolCalls.stream()
                        .allMatch(
                                call ->
                                        requestsQuietCompletion(call)
                                                || SUBAGENT_RECEIPT
                                                        .matcher(
                                                                resultsByCall.getOrDefault(
                                                                        call.getId(),
                                                                        new StringBuilder()))
                                                        .find())) {
            return;
        }

        String agentId = ctx.get("agentId");
        String userId = ctx.getUserId();
        messageBus
                .enqueueWakeup(
                        userId != null ? userId : "", sessionId, agentId != null ? agentId : "")
                .subscribe(
                        unused -> {},
                        error ->
                                log.warn(
                                        "Failed to enqueue wakeup for session {}: {}",
                                        sessionId,
                                        error.getMessage()));

        log.info(
                "Background tool '{}' completed, pushed result to inbox: session={}",
                toolNames,
                sessionId);
    }

    private String completionText(
            List<AgentEvent> events,
            List<ToolUseBlock> calls,
            Map<String, StringBuilder> resultsByCall,
            Agent agent,
            RuntimeContext ctx) {
        Map<String, String> previews = new HashMap<>();
        if (resultEviction != null) {
            for (ToolUseBlock call : calls) {
                StringBuilder own = resultsByCall.get(call.getId());
                if (own == null || own.isEmpty()) continue;
                String original = own.toString();
                String preview = resultEviction.prepareBackgroundResult(agent, ctx, call, original);
                if (!preview.equals(original)) {
                    previews.put(
                            call.getId(),
                            "Tool '" + call.getName() + "' (id=" + call.getId() + "):\n" + preview);
                }
            }
        }
        StringBuilder text = new StringBuilder();
        Set<String> emitted = new HashSet<>();
        for (AgentEvent event : events) {
            if (event instanceof ToolResultTextDeltaEvent delta) {
                String callId = resultCallId(delta, calls);
                String preview = previews.get(callId);
                if (preview == null) text.append(delta.getDelta());
                else if (emitted.add(callId)) text.append(preview).append('\n');
            }
        }
        return text.isEmpty() ? "(no output)" : text.toString();
    }

    private static String resultCallId(ToolResultTextDeltaEvent delta, List<ToolUseBlock> calls) {
        String id = delta.getToolCallId();
        return (id == null || id.isBlank()) && calls.size() == 1 ? calls.get(0).getId() : id;
    }

    private static boolean isSubagentCall(ToolUseBlock call) {
        return "agent_spawn".equals(call.getName()) || "agent_send".equals(call.getName());
    }

    private static boolean requestsQuietCompletion(ToolUseBlock call) {
        Object requested = call.getInput().get("wake_on_completion");
        return Boolean.FALSE.equals(requested)
                || "false".equalsIgnoreCase(String.valueOf(requested));
    }
}
