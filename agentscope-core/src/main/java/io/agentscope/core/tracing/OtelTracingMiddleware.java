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
package io.agentscope.core.tracing;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentStartEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ToolCallDeltaEvent;
import io.agentscope.core.event.ToolCallEndEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.Model;
import io.agentscope.core.tracing.OtelGenAiMessages.ToolCallSnapshot;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.instrumentation.reactor.v3_1.ContextPropagationOperator;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import reactor.core.publisher.Flux;
import reactor.util.context.ContextView;

/**
 * Middleware that adds OpenTelemetry tracing to the agent lifecycle.
 *
 * <p>Produces spans for:
 * <ul>
 *   <li>{@code invoke_agent <name>} — wraps the entire reply</li>
 *   <li>{@code chat <model>} — wraps each model API call</li>
 *   <li>{@code execute_tool <name>} — wraps each tool execution</li>
 * </ul>
 *
 * <p>Model-call spans report input/output token usage and the available cache, reasoning, and
 * tool-prompt token breakdowns using GenAI semantic-convention attributes. The tool-prompt
 * breakdown uses an AgentScope-specific attribute because it is not yet defined by the GenAI
 * convention.
 *
 * <p>Context propagation across Reactor's asynchronous chain is handled by
 * {@link ContextPropagationOperator}. The first constructor call registers that
 * operator once per JVM; operators assembled after registration are wrapped, while
 * previously assembled chains are not.
 *
 * <p>When no OTel SDK is configured (only the default no-op provider is
 * active), every hook short-circuits with near-zero overhead.
 *
 * <p>The no-argument constructor reads {@link GlobalOpenTelemetry} lazily when a hook runs.
 * Pass an application-owned SDK to {@link #OtelTracingMiddleware(OpenTelemetry)} when spans must
 * be recorded on that SDK instead. The caller owns that SDK's lifecycle; the global SDK is not
 * replaced. Use {@link Builder#tracer(Tracer)} to record spans on an application-owned tracer.
 *
 * <p>Chat spans record {@code gen_ai.provider.name} when the model reports a tracing provider
 * name. Conversation content is omitted by default because message bodies may contain sensitive
 * data; enable {@link Builder#captureMessageContent(boolean)} to emit {@code gen_ai.user.message},
 * {@code gen_ai.assistant.message}, and {@code gen_ai.system.message} span events.
 *
 * <p>Usage:
 * <pre>{@code
 * ReActAgent agent = ReActAgent.builder()
 *     .name("assistant")
 *     .model(model)
 *     .middleware(new OtelTracingMiddleware())
 *     .build();
 * }</pre>
 */
public class OtelTracingMiddleware implements MiddlewareBase {

    private static final String INSTRUMENTATION_NAME = "io.agentscope";

    private static final String GEN_AI_USAGE_INPUT_TOKENS = "gen_ai.usage.input_tokens";
    private static final String GEN_AI_USAGE_OUTPUT_TOKENS = "gen_ai.usage.output_tokens";
    private static final String GEN_AI_USAGE_CACHE_CREATION_INPUT_TOKENS =
            "gen_ai.usage.cache_creation.input_tokens";
    private static final String GEN_AI_USAGE_CACHE_READ_INPUT_TOKENS =
            "gen_ai.usage.cache_read.input_tokens";
    private static final String GEN_AI_USAGE_REASONING_OUTPUT_TOKENS =
            "gen_ai.usage.reasoning.output_tokens";
    private static final String AGENTSCOPE_USAGE_TOOL_USE_PROMPT_TOKENS =
            "agentscope.usage.tool_use_prompt_tokens";

    private static volatile boolean hookRegistered = false;

    private final Tracer tracer;

    private final boolean captureMessageContent;

    private final String providerName;

    /**
     * Creates middleware that reads {@link GlobalOpenTelemetry} lazily at hook execution, so the
     * SDK may be registered after construction.
     */
    public OtelTracingMiddleware() {
        this(null, false, null);
    }

    /**
     * Creates middleware that records spans on an application-owned OpenTelemetry SDK.
     *
     * <p>The tracer is resolved once and reused. The SDK is not registered as {@link
     * GlobalOpenTelemetry}, and its lifecycle is owned by the caller. This constructor still
     * installs the JVM-wide Reactor hook.
     *
     * @param openTelemetry application-owned OpenTelemetry instance; must not be null
     * @throws NullPointerException if {@code openTelemetry} is null
     */
    public OtelTracingMiddleware(OpenTelemetry openTelemetry) {
        this(
                Objects.requireNonNull(openTelemetry, "openTelemetry must not be null")
                        .getTracer(INSTRUMENTATION_NAME),
                false,
                null);
    }

    private OtelTracingMiddleware(
            Tracer tracer, boolean captureMessageContent, String providerName) {
        this.tracer = tracer;
        this.captureMessageContent = captureMessageContent;
        this.providerName = providerName;
        registerReactorHook();
    }

    /**
     * Creates a builder for tracing middleware with optional SDK, tracer, provider, and message
     * capture settings.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new Builder();
    }

    private static void registerReactorHook() {
        if (!hookRegistered) {
            synchronized (OtelTracingMiddleware.class) {
                if (!hookRegistered) {
                    ContextPropagationOperator.builder().build().registerOnEachOperator();
                    hookRegistered = true;
                }
            }
        }
    }

    /** Narrow declaration: subclasses overriding more hooks must extend this set. */
    @Override
    public Set<ExtensionPoint> activePoints() {
        return EnumSet.of(
                ExtensionPoint.ON_AGENT, ExtensionPoint.ON_MODEL_CALL, ExtensionPoint.ON_ACTING);
    }

    private Tracer getTracer() {
        if (tracer != null) {
            return tracer;
        }
        return GlobalOpenTelemetry.getTracer(INSTRUMENTATION_NAME);
    }

    private void setProviderName(Span span, Model model) {
        String resolved = OtelGenAiMessages.resolveProviderName(model, providerName);
        if (resolved != null && !resolved.isBlank()) {
            span.setAttribute(OtelGenAiMessages.GEN_AI_PROVIDER_NAME, resolved);
        }
    }

    // ------------------------------------------------------------------
    // onAgent — invoke_agent span
    // ------------------------------------------------------------------

    @Override
    public Flux<AgentEvent> onAgent(
            Agent agent,
            RuntimeContext ctx,
            AgentInput input,
            Function<AgentInput, Flux<AgentEvent>> next) {
        return Flux.deferContextual(
                ctxView -> {
                    Context parentContext = resolveOtelContext(ctxView);
                    var spanBuilder =
                            getTracer()
                                    .spanBuilder("invoke_agent " + agent.getName())
                                    .setParent(parentContext)
                                    .setAttribute("gen_ai.operation.name", "invoke_agent")
                                    .setAttribute("gen_ai.agent.name", agent.getName())
                                    .setAttribute(
                                            "gen_ai.agent.id",
                                            agent.getAgentId() != null ? agent.getAgentId() : "")
                                    .setAttribute(
                                            "gen_ai.request.messages.count",
                                            (long) input.msgs().size());
                    Span span = spanBuilder.startSpan();
                    setProviderName(span, null);

                    Context otelCtx = span.storeInContext(parentContext);
                    AtomicReference<Boolean> ended = new AtomicReference<>(false);

                    return ContextPropagationOperator.runWithContext(
                            next.apply(input)
                                    .doOnNext(
                                            event -> {
                                                if (event instanceof AgentStartEvent rse
                                                        && rse.getSource() == null
                                                        && rse.getReplyId() != null) {
                                                    span.setAttribute(
                                                            "agentscope.agent.reply_id",
                                                            rse.getReplyId());
                                                }
                                            })
                                    .doOnComplete(
                                            () -> {
                                                if (ended.compareAndSet(false, true)) {
                                                    span.setStatus(StatusCode.OK);
                                                    span.end();
                                                }
                                            })
                                    .doOnError(
                                            e -> {
                                                if (ended.compareAndSet(false, true)) {
                                                    span.setStatus(
                                                            StatusCode.ERROR, e.getMessage());
                                                    span.recordException(e);
                                                    span.end();
                                                }
                                            })
                                    .doOnCancel(
                                            () -> {
                                                if (ended.compareAndSet(false, true)) {
                                                    span.setStatus(StatusCode.ERROR, "cancelled");
                                                    span.end();
                                                }
                                            }),
                            otelCtx);
                });
    }

    // ------------------------------------------------------------------
    // onModelCall — chat span
    // ------------------------------------------------------------------

    @Override
    public Flux<AgentEvent> onModelCall(
            Agent agent,
            RuntimeContext ctx,
            ModelCallInput input,
            Function<ModelCallInput, Flux<AgentEvent>> next) {
        return Flux.deferContextual(
                ctxView -> {
                    Context parentContext = resolveOtelContext(ctxView);
                    Model model = input.model();
                    String modelName = model != null ? model.getModelName() : "unknown";
                    Span span =
                            getTracer()
                                    .spanBuilder("chat " + modelName)
                                    .setParent(parentContext)
                                    .setAttribute("gen_ai.operation.name", "chat")
                                    .setAttribute("gen_ai.request.model", modelName)
                                    .setAttribute(
                                            "gen_ai.request.messages.count",
                                            input.messages() != null
                                                    ? (long) input.messages().size()
                                                    : 0L)
                                    .setAttribute(
                                            "gen_ai.request.tools.count",
                                            input.tools() != null
                                                    ? (long) input.tools().size()
                                                    : 0L)
                                    .startSpan();
                    setProviderName(span, model);
                    if (captureMessageContent) {
                        OtelGenAiMessages.addInputMessageEvents(span, input.messages());
                    }

                    Context otelCtx = span.storeInContext(parentContext);
                    AtomicReference<Boolean> ended = new AtomicReference<>(false);
                    AssistantCapture assistantCapture =
                            captureMessageContent ? new AssistantCapture() : null;

                    return ContextPropagationOperator.runWithContext(
                            next.apply(input)
                                    .doOnNext(
                                            event -> {
                                                if (assistantCapture != null) {
                                                    assistantCapture.accept(event);
                                                }
                                                if (event instanceof ModelCallEndEvent mce) {
                                                    setModelResponseAttributes(span, mce);
                                                }
                                            })
                                    .doOnComplete(
                                            () -> {
                                                if (ended.compareAndSet(false, true)) {
                                                    emitAssistantMessage(span, assistantCapture);
                                                    span.setStatus(StatusCode.OK);
                                                    span.end();
                                                }
                                            })
                                    .doOnError(
                                            e -> {
                                                if (ended.compareAndSet(false, true)) {
                                                    emitAssistantMessage(span, assistantCapture);
                                                    span.setStatus(
                                                            StatusCode.ERROR, e.getMessage());
                                                    span.recordException(e);
                                                    span.end();
                                                }
                                            })
                                    .doOnCancel(
                                            () -> {
                                                if (ended.compareAndSet(false, true)) {
                                                    emitAssistantMessage(span, assistantCapture);
                                                    span.setStatus(StatusCode.ERROR, "cancelled");
                                                    span.end();
                                                }
                                            }),
                            otelCtx);
                });
    }

    // ------------------------------------------------------------------
    // onActing — execute_tool span
    // ------------------------------------------------------------------

    @Override
    public Flux<AgentEvent> onActing(
            Agent agent,
            RuntimeContext ctx,
            ActingInput input,
            Function<ActingInput, Flux<AgentEvent>> next) {
        return Flux.deferContextual(
                ctxView -> {
                    Context parentContext = resolveOtelContext(ctxView);
                    String toolNames =
                            input.toolCalls() != null
                                    ? input.toolCalls().stream()
                                            .map(ToolUseBlock::getName)
                                            .collect(Collectors.joining(", "))
                                    : "unknown";
                    String spanName = buildToolSpanName(input);

                    Span span =
                            getTracer()
                                    .spanBuilder("execute_tool " + spanName)
                                    .setParent(parentContext)
                                    .setAttribute("gen_ai.operation.name", "execute_tool")
                                    .setAttribute("gen_ai.tool.name", toolNames)
                                    .setAttribute(
                                            "gen_ai.tool.call.count",
                                            input.toolCalls() != null
                                                    ? (long) input.toolCalls().size()
                                                    : 0L)
                                    .startSpan();
                    setProviderName(span, null);

                    Context otelCtx = span.storeInContext(parentContext);
                    AtomicReference<Boolean> ended = new AtomicReference<>(false);
                    Set<String> callIds = ConcurrentHashMap.newKeySet();

                    return ContextPropagationOperator.runWithContext(
                            next.apply(input)
                                    .doOnNext(
                                            event -> {
                                                if (event instanceof ToolResultEndEvent tre
                                                        && tre.getToolCallId() != null) {
                                                    callIds.add(tre.getToolCallId());
                                                }
                                            })
                                    .doOnComplete(
                                            () -> {
                                                if (ended.compareAndSet(false, true)) {
                                                    setToolCallIds(span, callIds);
                                                    span.setStatus(StatusCode.OK);
                                                    span.end();
                                                }
                                            })
                                    .doOnError(
                                            e -> {
                                                if (ended.compareAndSet(false, true)) {
                                                    setToolCallIds(span, callIds);
                                                    span.setStatus(
                                                            StatusCode.ERROR, e.getMessage());
                                                    span.recordException(e);
                                                    span.end();
                                                }
                                            })
                                    .doOnCancel(
                                            () -> {
                                                if (ended.compareAndSet(false, true)) {
                                                    setToolCallIds(span, callIds);
                                                    span.setStatus(StatusCode.ERROR, "cancelled");
                                                    span.end();
                                                }
                                            }),
                            otelCtx);
                });
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    // Reads OTel Context from Reactor ContextView first; falls back to ThreadLocal
    // Context.current()
    // so spans created inside a reactive pipeline can find their parent even after a thread hop.
    private Context resolveOtelContext(ContextView ctxView) {
        return ContextPropagationOperator.getOpenTelemetryContextFromContextView(
                ctxView, Context.current());
    }

    // Uses the first tool name as the span name; appends "(+N more)" for batches to cap
    // cardinality.
    // Full tool name list is still available in the gen_ai.tool.name attribute.
    private static String buildToolSpanName(ActingInput input) {
        if (input.toolCalls() == null || input.toolCalls().isEmpty()) {
            return "unknown";
        }
        String first = input.toolCalls().get(0).getName();
        int rest = input.toolCalls().size() - 1;
        return rest > 0 ? first + " (+" + rest + " more)" : first;
    }

    private void setToolCallIds(Span span, Set<String> callIds) {
        if (!callIds.isEmpty()) {
            span.setAttribute("gen_ai.tool.call.id", String.join(",", callIds));
        }
    }

    private void setModelResponseAttributes(Span span, ModelCallEndEvent event) {
        if (event.getUsage() != null) {
            var usage = event.getUsage();
            span.setAttribute(GEN_AI_USAGE_INPUT_TOKENS, (long) usage.getInputTokens());
            span.setAttribute(GEN_AI_USAGE_OUTPUT_TOKENS, (long) usage.getOutputTokens());
            span.setAttribute(
                    GEN_AI_USAGE_CACHE_CREATION_INPUT_TOKENS,
                    (long) usage.getCacheCreationTokens());
            span.setAttribute(GEN_AI_USAGE_CACHE_READ_INPUT_TOKENS, (long) usage.getCachedTokens());
            span.setAttribute(
                    GEN_AI_USAGE_REASONING_OUTPUT_TOKENS, (long) usage.getReasoningTokens());
            span.setAttribute(
                    AGENTSCOPE_USAGE_TOOL_USE_PROMPT_TOKENS, (long) usage.getToolUsePromptTokens());
        }
    }

    private void emitAssistantMessage(Span span, AssistantCapture assistantCapture) {
        if (assistantCapture == null) {
            return;
        }
        OtelGenAiMessages.addAssistantMessageEvent(
                span, assistantCapture.content(), assistantCapture.toolCallsJson());
    }

    /**
     * Builder for {@link OtelTracingMiddleware}.
     *
     * <p>When both {@link #tracer(Tracer)} and {@link #openTelemetry(OpenTelemetry)} are set, the
     * tracer is used.
     */
    public static final class Builder {
        private OpenTelemetry openTelemetry;
        private Tracer tracer;
        private boolean captureMessageContent;
        private String providerName;

        private Builder() {}

        /**
         * Records spans on an application-owned OpenTelemetry SDK.
         *
         * @param openTelemetry application-owned SDK
         * @return this builder
         */
        public Builder openTelemetry(OpenTelemetry openTelemetry) {
            this.openTelemetry =
                    Objects.requireNonNull(openTelemetry, "openTelemetry must not be null");
            return this;
        }

        /**
         * Records spans on an application-owned tracer.
         *
         * @param tracer application-owned tracer
         * @return this builder
         */
        public Builder tracer(Tracer tracer) {
            this.tracer = Objects.requireNonNull(tracer, "tracer must not be null");
            return this;
        }

        /**
         * Enables emission of conversation content as GenAI span events. Disabled by default.
         *
         * @param captureMessageContent {@code true} to record message events
         * @return this builder
         */
        public Builder captureMessageContent(boolean captureMessageContent) {
            this.captureMessageContent = captureMessageContent;
            return this;
        }

        /**
         * Overrides {@code gen_ai.provider.name} for spans produced by this middleware.
         *
         * @param providerName provider name, or {@code null} to derive it from the model
         * @return this builder
         */
        public Builder providerName(String providerName) {
            this.providerName = providerName;
            return this;
        }

        /**
         * Builds the middleware.
         *
         * @return configured middleware
         */
        public OtelTracingMiddleware build() {
            Tracer resolvedTracer = tracer;
            if (resolvedTracer == null && openTelemetry != null) {
                resolvedTracer = openTelemetry.getTracer(INSTRUMENTATION_NAME);
            }
            return new OtelTracingMiddleware(resolvedTracer, captureMessageContent, providerName);
        }
    }

    private static final class AssistantCapture {
        private final StringBuilder content = new StringBuilder();
        private final Map<String, ToolCallBuffer> toolCalls = new LinkedHashMap<>();

        void accept(AgentEvent event) {
            if (event instanceof TextBlockDeltaEvent delta) {
                if (delta.getDelta() != null) {
                    content.append(delta.getDelta());
                }
            } else if (event instanceof ToolCallStartEvent start) {
                toolCalls.put(
                        toolCallKey(start.getToolCallId(), start.getToolCallName()),
                        new ToolCallBuffer(start.getToolCallId(), start.getToolCallName()));
            } else if (event instanceof ToolCallDeltaEvent delta) {
                ToolCallBuffer buffer =
                        toolCalls.computeIfAbsent(
                                toolCallKey(delta.getToolCallId(), delta.getToolCallName()),
                                ignored ->
                                        new ToolCallBuffer(
                                                delta.getToolCallId(), delta.getToolCallName()));
                if (delta.getDelta() != null) {
                    buffer.arguments.append(delta.getDelta());
                }
            } else if (event instanceof ToolCallEndEvent end) {
                toolCalls.computeIfAbsent(
                        toolCallKey(end.getToolCallId(), end.getToolCallName()),
                        ignored -> new ToolCallBuffer(end.getToolCallId(), end.getToolCallName()));
            }
        }

        String content() {
            return content.toString();
        }

        String toolCallsJson() {
            if (toolCalls.isEmpty()) {
                return null;
            }
            List<ToolCallSnapshot> snapshots = new ArrayList<>();
            for (ToolCallBuffer buffer : toolCalls.values()) {
                snapshots.add(
                        new ToolCallSnapshot(buffer.id, buffer.name, buffer.arguments.toString()));
            }
            return OtelGenAiMessages.serializeToolCalls(snapshots);
        }

        private static String toolCallKey(String id, String name) {
            if (id != null && !id.isBlank()) {
                return id;
            }
            return name != null ? name : "";
        }
    }

    private static final class ToolCallBuffer {
        private final String id;
        private final String name;
        private final StringBuilder arguments = new StringBuilder();

        ToolCallBuffer(String id, String name) {
            this.id = id;
            this.name = name;
        }
    }
}
