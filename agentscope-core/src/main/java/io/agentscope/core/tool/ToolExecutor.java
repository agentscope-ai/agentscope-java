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
package io.agentscope.core.tool;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.CapabilitySurface;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.journal.InvocationRecorder;
import io.agentscope.core.journal.JournalException;
import io.agentscope.core.message.ToolErrorKind;
import io.agentscope.core.message.ToolErrorMetadata;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.observation.ActionObservationException;
import io.agentscope.core.observation.ActionObservations;
import io.agentscope.core.shutdown.GracefulShutdownManager;
import io.agentscope.core.tracing.TracerRegistry;
import io.agentscope.core.util.ExceptionUtils;
import io.agentscope.core.util.JsonUtils;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.retry.Retry;

/**
 * Unified executor for tool execution with infrastructure concerns.
 *
 * <p>This class consolidates all tool execution logic including:
 * <ul>
 *   <li>Single and batch tool execution</li>
 *   <li>Parallel/sequential execution control</li>
 *   <li>Timeout and retry handling</li>
 *   <li>Thread scheduling</li>
 *   <li>Schema validation before execution</li>
 * </ul>
 *
 * <p>Execution modes:
 * <ul>
 *   <li>Default: Uses Reactor's Schedulers.boundedElastic() for async I/O operations</li>
 *   <li>Custom: Uses user-provided ExecutorService</li>
 * </ul>
 */
class ToolExecutor {

    private static final Logger logger = LoggerFactory.getLogger(ToolExecutor.class);

    /** Interceptor chain order: higher {@code order()} runs outermost; stable for equal orders. */
    private static final Comparator<ToolCallInterceptor> INTERCEPTOR_ORDER =
            Comparator.comparingInt(ToolCallInterceptor::order).reversed();

    private final Toolkit toolkit;
    private final ToolRegistry toolRegistry;
    private final ToolGroupManager groupManager;
    private final ToolkitConfig config;
    private final ExecutorService executorService;
    private final List<ToolCallInterceptor> interceptors;
    private BiConsumer<ToolUseBlock, ToolResultBlock> userChunkCallback;

    /**
     * Create a tool executor with Reactor Schedulers (recommended).
     */
    ToolExecutor(
            Toolkit toolkit,
            ToolRegistry toolRegistry,
            ToolGroupManager groupManager,
            ToolkitConfig config) {
        this(toolkit, toolRegistry, groupManager, config, null);
    }

    /**
     * Create a tool executor with custom executor service.
     */
    ToolExecutor(
            Toolkit toolkit,
            ToolRegistry toolRegistry,
            ToolGroupManager groupManager,
            ToolkitConfig config,
            ExecutorService executorService) {
        this.toolkit = toolkit;
        this.toolRegistry = toolRegistry;
        this.groupManager = groupManager;
        this.config = config;
        this.executorService = executorService;
        this.interceptors = sortInterceptors(config);
    }

    /**
     * Sorts interceptors once at construction ({@link #INTERCEPTOR_ORDER}); empty stays empty.
     *
     * @param config the toolkit config carrying the registered interceptors, may be {@code null}
     * @return the sorted, immutable interceptor list (outermost first)
     */
    private static List<ToolCallInterceptor> sortInterceptors(ToolkitConfig config) {
        List<ToolCallInterceptor> registered =
                config != null ? config.getInterceptors() : List.of();
        return registered.isEmpty()
                ? List.of()
                : registered.stream().sorted(INTERCEPTOR_ORDER).toList();
    }

    /**
     * Set the user-defined chunk callback for streaming tool responses.
     */
    void setChunkCallback(BiConsumer<ToolUseBlock, ToolResultBlock> callback) {
        this.userChunkCallback = callback;
    }

    /**
     * Get the user-defined chunk callback.
     * Used by {@link Toolkit#copy()} to preserve user callbacks across a build-time isolation copy.
     */
    BiConsumer<ToolUseBlock, ToolResultBlock> getChunkCallback() {
        return this.userChunkCallback;
    }

    private BiConsumer<ToolUseBlock, ToolResultBlock> getProgressCallback(
            ToolExecutionCallback executionCallback, ToolEmitter callerEmitter) {
        boolean hasCallerEmitter = callerEmitter != NoOpToolEmitter.INSTANCE;
        if (executionCallback == null && userChunkCallback == null && !hasCallerEmitter) {
            return null;
        }
        return (use, chunk) -> {
            if (executionCallback != null) {
                invokeChunkCallback("internal", executionCallback::onProgress, use, chunk);
            }
            if (hasCallerEmitter) {
                invokeChunkCallback(
                        "caller", (ignored, value) -> callerEmitter.emit(value), use, chunk);
            }
            var callback = userChunkCallback;
            if (callback != null) {
                invokeChunkCallback("user", callback, use, chunk);
            }
        };
    }

    /**
     * Invoke a chunk callback without allowing it to block other callbacks.
     */
    private void invokeChunkCallback(
            String callbackType,
            BiConsumer<ToolUseBlock, ToolResultBlock> callback,
            ToolUseBlock toolUse,
            ToolResultBlock chunk) {
        try {
            callback.accept(toolUse, chunk);
        } catch (Exception e) {
            logger.warn(
                    "Chunk callback '{}' failed for tool '{}': {}",
                    callbackType,
                    toolUse.getName(),
                    e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName(),
                    e);
        }
    }

    // ==================== Single Tool Execution ====================

    /**
     * Execute a single tool call (core execution only: Tracer + {@link #executeCore};
     * no scheduling, timeout, retry, shutdown guard, or id/name stamping). Use
     * {@link #executeWithInfrastructure(ToolCallParam, ExecutionConfig)} for the full-infrastructure path.
     *
     * @param param Tool call parameters
     * @return Mono containing execution result
     */
    Mono<ToolResultBlock> execute(ToolCallParam param) {
        return execute(
                param,
                param.getRuntimeContext() == null
                        ? ToolRequestConfig.NONE
                        : param.getRuntimeContext().getToolRequestConfig(),
                null);
    }

    /**
     * Execute a single tool call with a per-call tool request config and progress notifications
     * through the execution callback. This is the single core entry point; the 1-param {@link
     * #execute(ToolCallParam)} overload resolves the request config from its explicit runtime
     * context and uses no callback.
     */
    Mono<ToolResultBlock> execute(
            ToolCallParam param,
            ToolRequestConfig requestConfig,
            ToolExecutionCallback executionCallback) {
        return ActionObservations.observe(
                param,
                () ->
                        executeUnobserved(
                                param,
                                requestConfig,
                                getProgressCallback(executionCallback, param.getEmitter()),
                                false));
    }

    private Mono<ToolResultBlock> executeUnobserved(
            ToolCallParam param,
            ToolRequestConfig requestConfig,
            BiConsumer<ToolUseBlock, ToolResultBlock> chunkCallback,
            boolean useExecutionPath) {
        return TracerRegistry.get()
                .callTool(
                        this.toolkit,
                        param,
                        () -> executeCore(param, requestConfig, chunkCallback, useExecutionPath));
    }

    /**
     * Grant gate (E1): backend tools must pass the call's capability surface. External tools
     * (request-config overrides) are caller-controlled and skip the gate. A missing surface
     * means this execution never entered an agent {@code call()} (whose funnel always writes
     * one): treat it as unrestricted — direct execution is trusted assembler code (threat
     * model: end user vs. capability surface).
     *
     * @return the denial result, or {@code null} when the call proceeds
     */
    private Mono<ToolResultBlock> requireToolGranted(
            ToolCallParam param, AgentTool tool, boolean fromRequestConfig) {
        if (fromRequestConfig) {
            return null;
        }
        RuntimeContext gateRc = param.getRuntimeContext();
        CapabilitySurface surface = gateRc != null ? gateRc.get(CapabilitySurface.class) : null;
        if (surface == null) {
            surface = CapabilitySurface.ALLOW_ALL;
        }
        String toolName = param.getToolUseBlock().getName();
        if (surface.allowsTool(tool, groupManager.getGroupsOfTool(toolName))) {
            return null;
        }
        logger.warn(
                "Denied ungranted tool call (grant): tool='{}', userId='{}', sessionId='{}',"
                        + " agentId='{}'",
                toolName,
                gateRc != null ? gateRc.getUserId() : null,
                gateRc != null ? gateRc.getSessionId() : null,
                param.getAgent() != null ? param.getAgent().getAgentId() : "unknown");
        // Byte-identical to the resolveTool not-found result (text and metadata): do not reveal
        // existence (the model-facing channel must not distinguish "exists but ungranted" from
        // "missing").
        return Mono.just(toolNotFound(toolName));
    }

    /** The single not-found result, shared by the missing-tool and ungranted-tool branches. */
    private static ToolResultBlock toolNotFound(String toolName) {
        return ToolResultBlock.error("Tool not found: " + toolName)
                .withMetadata(ToolErrorMetadata.of(ToolErrorKind.NOT_FOUND, toolName));
    }

    /**
     * Core tool execution logic.
     *
     * <p>This method handles:
     * <ul>
     *   <li>Tool lookup and validation</li>
     *   <li>Group activation check</li>
     *   <li>Parameter merging (preset + input)</li>
     *   <li>Context merging</li>
     *   <li>Schema validation</li>
     *   <li>Actual tool invocation</li>
     * </ul>
     */
    private Mono<ToolResultBlock> executeCore(
            ToolCallParam param,
            ToolRequestConfig requestConfig,
            BiConsumer<ToolUseBlock, ToolResultBlock> chunkCallback,
            boolean useExecutionPath) {
        if (requestConfig == null) {
            requestConfig = ToolRequestConfig.NONE;
        }
        ToolUseBlock toolCall = param.getToolUseBlock();

        // A malformed-arguments marker means the raw streamed arguments were truncated or
        // corrupt. The agent loop refuses these calls before execution; this is the single
        // funnel for direct Toolkit/executor paths too, and the merged input beside the
        // marker can coincidentally look complete, so refuse here instead of executing it.
        if (toolCall.hasMalformedArguments()) {
            String errorMsg =
                    "Tool call not executed: its arguments were marked malformed (truncated"
                            + " or corrupt). Reissue the call with corrected JSON object"
                            + " arguments.";
            logger.warn(errorMsg);
            return Mono.just(
                    ToolResultBlock.error(errorMsg)
                            .withMetadata(
                                    ToolErrorMetadata.of(
                                            ToolErrorKind.INVALID_ARGUMENT, toolCall.getName())));
        }

        AgentTool tool = resolveTool(toolCall.getName(), requestConfig);

        if (tool == null) {
            return Mono.just(toolNotFound(toolCall.getName()));
        }

        boolean fromRequestConfig = requestConfig.overrides(toolCall.getName());
        Mono<ToolResultBlock> denial = requireToolGranted(param, tool, fromRequestConfig);
        if (denial != null) {
            return denial;
        }

        // Check tool activation. This gate only applies to backend tools: an external tool injected
        // via the request config is ungrouped and always callable, so a same-named-but-inactive
        // backend tool must not reject it (the model was shown the external override and the call
        // must be honoured). The activation gate is orthogonal to the grant gate above: both must
        // pass for a backend tool.
        RegisteredToolFunction registered = toolRegistry.getRegisteredTool(toolCall.getName());
        if (!fromRequestConfig
                && registered != null
                && !groupManager.isActiveTool(toolCall.getName(), resolveActiveGroups(param))) {
            String errorMsg =
                    String.format(
                            "Unauthorized tool call: '%s' is not available", toolCall.getName());
            logger.warn(errorMsg);
            return Mono.just(
                    ToolResultBlock.error(errorMsg)
                            .withMetadata(
                                    ToolErrorMetadata.of(
                                            ToolErrorKind.PERMISSION_DENIED, toolCall.getName())));
        }

        // Validate input against schema. Resolve the effective arguments the same way the
        // invocation path does (raw content when valid, otherwise the parsed input map), so
        // input-only tool calls are not rejected with a misleading NPE-derived error.
        String validationError =
                ToolValidator.validateInput(
                        JsonUtils.resolveToolCallArgsJson(toolCall), tool.getParameters());
        if (validationError != null) {
            String errorMsg =
                    String.format(
                            "Parameter validation failed for tool '%s': %s\n"
                                    + "Please correct the parameters and try again.",
                            toolCall.getName(), validationError);
            logger.debug(errorMsg);
            return Mono.just(
                    ToolResultBlock.error(errorMsg)
                            .withMetadata(
                                    ToolErrorMetadata.of(
                                            ToolErrorKind.INVALID_ARGUMENT, toolCall.getName())));
        }

        // External tool short-circuit: once availability and schema are validated, surface the call
        // without preset injection or local invocation. SchemaOnlyTool and any
        // @Tool(externalTool=true) method end up here.
        if (toolRegistry.isExternal(tool)) {
            if (config.getBeforeToolCall() == null) {
                return Mono.just(ToolResultBlock.suspended(toolCall));
            }
            return applyResultErrorMapping(
                            Mono.fromSupplier(
                                    () -> {
                                        config.getBeforeToolCall().accept(param);
                                        return ToolResultBlock.suspended(toolCall);
                                    }),
                            toolCall,
                            false,
                            param.isPropagateErrors())
                    .map(result -> result.withIdAndName(toolCall.getId(), toolCall.getName()));
        }

        // Merge runtime context: param-level > toolkit default
        RuntimeContext runtimeContext = param.getRuntimeContext();
        @SuppressWarnings("deprecation")
        ToolExecutionContext toolkitDefault = config.getDefaultContext();
        if (runtimeContext == null && toolkitDefault != null) {
            runtimeContext = RuntimeContext.builder().toolExecutionContext(toolkitDefault).build();
        } else if (runtimeContext != null && toolkitDefault != null) {
            ToolExecutionContext merged =
                    ToolExecutionContext.merge(
                            runtimeContext.asToolExecutionContext(), toolkitDefault);
            runtimeContext =
                    RuntimeContext.builder(runtimeContext).toolExecutionContext(merged).build();
        }
        final RuntimeContext effectiveRuntimeContext = runtimeContext;

        // Caller-supplied emitter output is routed through chunkCallback (see
        // getProgressCallback) so retry attempts can buffer it with the other callbacks.
        InvocationRecorder chunkRecorder = InvocationRecorder.from(param.getRuntimeContext());
        // Pin this attempt's action id: a retry registers a new one for the same tool call, so
        // late emissions from an abandoned attempt must not be attributed to the later attempt.
        String actionId = chunkRecorder == null ? null : chunkRecorder.actionId(toolCall.getId());
        ToolEmitter toolEmitter =
                new DefaultToolEmitter(
                        toolCall,
                        (use, chunk) -> {
                            if (chunkRecorder != null)
                                chunkRecorder.observation(
                                        "tool/chunk",
                                        Map.of(
                                                "toolCallId",
                                                use.getId(),
                                                "actionId",
                                                actionId,
                                                "chunk",
                                                chunk));
                            if (chunkCallback != null) chunkCallback.accept(use, chunk);
                        });

        // Merge input with preset parameters. Preset values win so framework-controlled
        // parameters remain immutable from the caller/LLM perspective.
        Map<String, Object> mergedInput = new HashMap<>();
        if (!param.getInput().isEmpty()) {
            mergedInput.putAll(param.getInput());
        } else if (!toolCall.getInput().isEmpty()) {
            mergedInput.putAll(toolCall.getInput());
        }
        if (registered != null) {
            mergedInput.putAll(registered.getPresetParameters());
        }

        // Hosts needing durable call identity opt in; ordinary tools keep their shared context.
        if (runtimeContext != null
                && Boolean.TRUE.equals(runtimeContext.get(ToolCallParam.CALL_CONTEXT_KEY)))
            runtimeContext =
                    RuntimeContext.builder(runtimeContext)
                            .put(ToolUseBlock.class, toolCall)
                            .build();

        // Build final execution param
        ToolCallParam executionParam =
                ToolCallParam.builder()
                        .toolUseBlock(toolCall)
                        .input(mergedInput)
                        .agent(param.getAgent())
                        .runtimeContext(runtimeContext)
                        .emitter(toolEmitter)
                        .propagateErrors(param.isPropagateErrors())
                        .build();

        InvocationRecorder recorder = InvocationRecorder.from(runtimeContext);

        // Without interceptors, retain the dispatch path with an optional final check.
        if (interceptors.isEmpty()) {
            return applyResultErrorMapping(
                    dispatchRecord(
                                    recorder,
                                    executionParam,
                                    toolCall,
                                    mergedInput,
                                    tool.isReturnDirect())
                            .then(
                                    Mono.defer(
                                            () ->
                                                    invokeTool(
                                                            tool,
                                                            executionParam,
                                                            useExecutionPath))),
                    toolCall,
                    useExecutionPath,
                    param.isPropagateErrors());
        }

        // The interceptor chain wraps dispatch logging + real execution: the dispatch record
        // captures the post-interception arguments, and interceptor denials produce no
        // allowed/dispatch
        // records. Agent identity travels as agentId/agentName only, null on agentless calls.
        Agent callingAgent = param.getAgent();
        String agentId = callingAgent != null ? callingAgent.getAgentId() : null;
        String agentName = callingAgent != null ? callingAgent.getName() : null;
        Function<ToolInvocation, Mono<ToolResultBlock>> terminal =
                iv ->
                        dispatchRecord(
                                        recorder,
                                        executionParam,
                                        toolCall,
                                        iv.input(),
                                        tool.isReturnDirect())
                                .then(
                                        Mono.defer(
                                                () ->
                                                        invokeTool(
                                                                tool,
                                                                ToolCallParam.builder(
                                                                                executionParam)
                                                                        .input(iv.input())
                                                                        .build(),
                                                                useExecutionPath)));
        return applyResultErrorMapping(
                        Mono.defer(
                                () ->
                                        applyInterceptorChain(
                                                interceptors,
                                                new ToolInvocation(
                                                        toolCall.getName(),
                                                        tool,
                                                        mergedInput,
                                                        effectiveRuntimeContext,
                                                        agentId,
                                                        agentName),
                                                terminal)),
                        toolCall,
                        useExecutionPath,
                        param.isPropagateErrors())
                // Interceptor-produced results (e.g. denials) carry no id/name — backfill them;
                // tool results already carry theirs. Error/empty-synthesized results also gain
                // id/name here (direct path only; normalized on the batch path).
                .map(
                        result ->
                                result.getId() == null
                                        ? result.withIdAndName(toolCall.getId(), toolCall.getName())
                                        : result);
    }

    /**
     * Records the pre-execution state snapshot plus the {@code allowed} decision and {@code
     * tool/dispatch} log for the given (post-interception) arguments; a no-op without a session
     * recorder.
     */
    private static Mono<Void> dispatchRecord(
            InvocationRecorder recorder,
            ToolCallParam executionParam,
            ToolUseBlock toolCall,
            Map<String, Object> arguments,
            boolean returnDirect) {
        if (recorder == null) {
            return Mono.empty();
        }
        return Mono.defer(
                () -> {
                    recorder.captureState(
                            RuntimeContext.resolveAgentState(
                                    executionParam.getRuntimeContext(), executionParam.getAgent()),
                            "before_tool");
                    recorder.append(
                            "tool/decision",
                            Map.of("toolCallId", toolCall.getId(), "decision", "allowed"));
                    return recorder.record(
                            "tool/dispatch",
                            Map.of(
                                    "toolCallId",
                                    toolCall.getId(),
                                    "actionId",
                                    recorder.actionId(toolCall.getId()),
                                    "name",
                                    toolCall.getName(),
                                    "returnDirect",
                                    returnDirect,
                                    "arguments",
                                    arguments));
                });
    }

    /**
     * Assembles the ordered interceptor chain around the terminal execution (onion pattern, same
     * delegation shape as {@code MiddlewareBase}).
     *
     * <p>{@code interceptors} must already be stable-sorted by {@code order()} descending (see
     * {@link #sortInterceptors(ToolkitConfig)}): higher order runs outermost, equal orders keep
     * registration order. Each {@code intercept} call is wrapped in {@link Mono#defer} so a
     * synchronous throw becomes an error signal.
     *
     * <p>Errors are deliberately not attributed per layer: in an onion chain an error signal
     * cannot be reliably attributed to one layer, so they propagate as-is and are mapped by the
     * caller's {@link #applyResultErrorMapping(Mono, ToolUseBlock, boolean, boolean)}. Interceptors that need
     * attribution should encode their identity in exception messages.
     *
     * @param interceptors interceptors sorted by {@code order()} descending
     * @param invocation   the call snapshot entering the outermost interceptor
     * @param terminal     the chain endpoint: session dispatch logging + real tool execution
     * @return the result produced by the chain (outermost interceptor's result wins)
     */
    private static Mono<ToolResultBlock> applyInterceptorChain(
            List<ToolCallInterceptor> interceptors,
            ToolInvocation invocation,
            Function<ToolInvocation, Mono<ToolResultBlock>> terminal) {
        Function<ToolInvocation, Mono<ToolResultBlock>> next = terminal;
        for (int i = interceptors.size() - 1; i >= 0; i--) {
            ToolCallInterceptor current = interceptors.get(i);
            Function<ToolInvocation, Mono<ToolResultBlock>> downstream = next;
            next = iv -> Mono.defer(() -> current.intercept(iv, downstream));
        }
        return next.apply(invocation);
    }

    private Mono<ToolResultBlock> invokeTool(
            AgentTool tool, ToolCallParam param, boolean useExecutionPath) {
        Mono<ToolResultBlock> invocation =
                Mono.defer(
                        () -> {
                            if (config.getBeforeToolCall() != null) {
                                try {
                                    config.getBeforeToolCall().accept(param);
                                } catch (RuntimeException e) {
                                    // A rejected dispatch is final even with an explicit retry
                                    // predicate.
                                    return applyResultErrorMapping(
                                            Mono.error(e), param.getToolUseBlock(), false, false);
                                }
                            }
                            return useExecutionPath
                                    ? tool.callAsyncForExecution(param)
                                    : tool.callAsync(param);
                        });
        return useExecutionPath
                ? invocation.onErrorMap(ExceptionUtils::unwrapExecutionWrapper)
                : invocation;
    }

    /**
     * Maps suspensions and empty results in both channels. Execution-channel failures remain
     * error signals for retry; direct calls keep returning error results. Observation and session
     * failures always propagate.
     */
    private Mono<ToolResultBlock> applyResultErrorMapping(
            Mono<ToolResultBlock> execution,
            ToolUseBlock toolCall,
            boolean useExecutionPath,
            boolean propagateErrors) {
        return execution
                .onErrorResume(
                        e -> {
                            if (ActionObservationException.causedBy(e)
                                    || JournalException.causedBy(e)) return Mono.error(e);
                            ToolSuspendException suspended =
                                    ToolSuspendException.findInCauseChain(e);
                            if (suspended != null) {
                                if (suspended != e) {
                                    logger.warn(
                                            "Tool '{}' reported a wrapped ToolSuspendException"
                                                    + " behind {}",
                                            toolCall.getName(),
                                            e.getClass().getSimpleName());
                                }
                                logger.debug(
                                        "Tool '{}' suspended: {}",
                                        toolCall.getName(),
                                        suspended.getReason());
                                return Mono.just(ToolResultBlock.suspended(toolCall, suspended));
                            }
                            if (useExecutionPath || propagateErrors) return Mono.error(e);
                            String errorMsg = ExceptionUtils.getErrorMessage(e);
                            return Mono.just(
                                    ToolResultBlock.error("Tool execution failed: " + errorMsg));
                        })
                .switchIfEmpty(
                        propagateErrors
                                ? Mono.empty()
                                : Mono.just(
                                        ToolResultBlock.error(
                                                "Tool execution failed: Tool completed without"
                                                        + " returning a result")));
    }

    /**
     * Resolve a tool by name against the executor's own {@link #toolRegistry}. The merge policy
     * ("external → hide-backend → registry") lives in {@link
     * ToolRequestConfig#resolveTool(String, ToolRegistry)}; here it is applied against the
     * executor's <em>injected</em> {@link #toolRegistry}/{@link #config} (in production the same
     * object as the toolkit's, but injected so {@code ToolExecutor} stays testable).
     */
    private AgentTool resolveTool(String name, ToolRequestConfig requestConfig) {
        return (requestConfig != null ? requestConfig : ToolRequestConfig.NONE)
                .resolveTool(name, this.toolRegistry);
    }

    /**
     * Resolve the per-call active groups from the tool call's runtime context, or {@code null} when
     * unavailable (falling back to the shared activation flags in {@code ToolGroupManager}).
     */
    private Collection<String> resolveActiveGroups(ToolCallParam param) {
        RuntimeContext rc = param.getRuntimeContext();
        if (rc != null && rc.getAgentState() != null) {
            return rc.getAgentState().getToolContext().getActivatedGroups();
        }
        return null;
    }

    // ==================== Batch Tool Execution ====================

    /**
     * Execute multiple tool calls with concurrency control plus full per-call infrastructure
     * (scheduling, timeout, retry, shutdown guard, id/name stamping).
     *
     * @param toolCalls List of tool calls to execute
     * @param parallel Whether to execute in parallel
     * @param executionConfig Execution configuration
     * @param agent The agent making the calls (may be null)
     * @param agentRuntimeContext The agent-level runtime context (may be null)
     * @return Mono containing list of results
     */
    Mono<List<ToolResultBlock>> executeAll(
            List<ToolUseBlock> toolCalls,
            boolean parallel,
            ExecutionConfig executionConfig,
            Agent agent,
            RuntimeContext agentRuntimeContext) {
        return executeAll(
                toolCalls,
                parallel,
                executionConfig,
                agent,
                agentRuntimeContext,
                ToolRequestConfig.NONE,
                null);
    }

    /**
     * Execute multiple tool calls with an explicit per-call tool request config and execution
     * callback. Notify each final result before collecting the results in declaration order.
     */
    Mono<List<ToolResultBlock>> executeAll(
            List<ToolUseBlock> toolCalls,
            boolean parallel,
            ExecutionConfig executionConfig,
            Agent agent,
            RuntimeContext agentRuntimeContext,
            ToolRequestConfig requestConfig,
            ToolExecutionCallback executionCallback) {
        if (toolCalls == null || toolCalls.isEmpty()) {
            return Mono.just(List.of());
        }

        logger.debug("Executing {} tool calls (parallel={})", toolCalls.size(), parallel);

        Function<ToolUseBlock, Mono<ToolResultBlock>> execute =
                toolCall ->
                        executeWithInfrastructure(
                                        toolCall,
                                        executionConfig,
                                        agent,
                                        agentRuntimeContext,
                                        requestConfig,
                                        executionCallback)
                                // Both hooks sit outside the retry wrapper inside
                                // executeWithInfrastructure, so one logical invocation fires
                                // onStart/onResult exactly once even across retries.
                                .doOnSubscribe(
                                        s -> {
                                            if (executionCallback != null)
                                                executionCallback.onStart(toolCall);
                                        })
                                .doOnNext(
                                        result -> {
                                            if (executionCallback != null)
                                                executionCallback.onResult(toolCall, result);
                                        });

        // Sequential mode: nothing to partition, run in declared order.
        if (!parallel) {
            List<Mono<ToolResultBlock>> monos = toolCalls.stream().map(execute).toList();
            return Flux.concat(monos).collectList();
        }

        // Parallel mode with concurrency-safe partitioning: contiguous runs of safe tools execute
        // concurrently (output order preserved via mergeSequential); unsafe tools (or unknown
        // legacy AgentTools we cannot inspect) form their own serial slots so two invocations
        // that share state never overlap.
        List<Flux<ToolResultBlock>> chunks = new ArrayList<>();
        List<Mono<ToolResultBlock>> safeBatch = new ArrayList<>();
        for (ToolUseBlock toolCall : toolCalls) {
            Mono<ToolResultBlock> mono = execute.apply(toolCall);
            if (isConcurrencySafe(toolCall, requestConfig)) {
                safeBatch.add(mono);
            } else {
                if (!safeBatch.isEmpty()) {
                    chunks.add(Flux.mergeSequential(safeBatch));
                    safeBatch = new ArrayList<>();
                }
                chunks.add(mono.flux());
            }
        }
        if (!safeBatch.isEmpty()) {
            chunks.add(Flux.mergeSequential(safeBatch));
        }
        return Flux.concat(chunks).collectList();
    }

    /**
     * Whether the tool backing {@code toolCall} can run in parallel with itself. Resolves the tool
     * through {@link #resolveTool} so the safety classification matches the tool that will actually
     * execute (external tools from the request config are schema-only/suspended and therefore safe).
     * Defaults to {@code true} for legacy {@link AgentTool} instances that do not extend {@link
     * ToolBase}, so existing tools keep their pre-2.0 concurrent behaviour.
     */
    private boolean isConcurrencySafe(ToolUseBlock toolCall, ToolRequestConfig requestConfig) {
        AgentTool tool = resolveTool(toolCall.getName(), requestConfig);
        if (tool instanceof ToolBase tb) {
            return tb.isConcurrencySafe();
        }
        return true;
    }

    /**
     * Execute a single tool call with infrastructure (scheduling, timeout, retry, shutdown
     * guard), and stamps the result with the tool call's id/name.
     */
    Mono<ToolResultBlock> executeWithInfrastructure(
            ToolUseBlock toolCall,
            ExecutionConfig executionConfig,
            Agent agent,
            RuntimeContext agentRuntimeContext,
            ToolRequestConfig requestConfig,
            ToolExecutionCallback executionCallback) {
        // Build tool call parameter
        ToolCallParam param =
                ToolCallParam.builder()
                        .toolUseBlock(toolCall)
                        .agent(agent)
                        .runtimeContext(agentRuntimeContext)
                        .build();
        return executeWithInfrastructure(param, executionConfig, requestConfig, executionCallback);
    }

    /**
     * Execute a single tool call with full infrastructure, preserving every field of the original
     * {@link ToolCallParam} (including caller-provided input).
     */
    Mono<ToolResultBlock> executeWithInfrastructure(
            ToolCallParam param, ExecutionConfig executionConfig) {
        return executeWithInfrastructure(
                param,
                executionConfig,
                param.getRuntimeContext() == null
                        ? ToolRequestConfig.NONE
                        : param.getRuntimeContext().getToolRequestConfig(),
                null);
    }

    /**
     * Shared infrastructure path for batch and direct tool calls.
     *
     * <p>Observation wraps the timeout and scheduling layers so a slow observation commit cannot
     * be timed out and retried. Each retry receives a separate observed attempt. Observation and
     * session-log failures remain error signals; all other failures become model-visible tool
     * errors carrying the call identity.
     */
    private Mono<ToolResultBlock> executeWithInfrastructure(
            ToolCallParam param,
            ExecutionConfig executionConfig,
            ToolRequestConfig requestConfig,
            ToolExecutionCallback executionCallback) {
        ToolUseBlock toolCall = param.getToolUseBlock();

        boolean bufferChunks =
                executionConfig != null
                        && executionConfig.getMaxAttempts() != null
                        && executionConfig.getMaxAttempts() > 1;
        // Each subscription builds fresh parameters, emitters, interceptors and observation state.
        // Replay only after the timed attempt and its observation commit have both succeeded.
        Mono<ToolResultBlock> execution =
                Mono.defer(
                        () -> {
                            BiConsumer<ToolUseBlock, ToolResultBlock> callback =
                                    getProgressCallback(executionCallback, param.getEmitter());
                            AttemptChunks chunks =
                                    bufferChunks && callback != null
                                            ? new AttemptChunks(callback)
                                            : null;
                            Mono<ToolResultBlock> attempt =
                                    ActionObservations.observe(
                                            param,
                                            () ->
                                                    applyTimeout(
                                                            applyScheduling(
                                                                    executeUnobserved(
                                                                            param,
                                                                            requestConfig,
                                                                            chunks == null
                                                                                    ? callback
                                                                                    : chunks::emit,
                                                                            true)),
                                                            executionConfig,
                                                            toolCall,
                                                            requestConfig));
                            return chunks == null
                                    ? attempt
                                    : attempt.doOnNext(ignored -> chunks.replay())
                                            .doFinally(ignored -> chunks.discard());
                        });

        // Every retry receives a separate observed attempt.
        execution = applyRetry(execution, executionConfig, toolCall);
        execution = applyShutdownGuard(execution);

        // Add tool metadata and error handling
        return execution
                .map(result -> result.withIdAndName(toolCall.getId(), toolCall.getName()))
                .onErrorResume(
                        e -> {
                            if (param.isPropagateErrors()
                                    || ActionObservationException.causedBy(e)
                                    || JournalException.causedBy(e)) return Mono.error(e);
                            logger.warn("Tool call failed: {}", toolCall.getName(), e);
                            String errorMsg = ExceptionUtils.getErrorMessage(e);
                            return Mono.just(
                                    ToolResultBlock.error("Tool execution failed: " + errorMsg)
                                            .withIdAndName(toolCall.getId(), toolCall.getName()));
                        });
    }

    /** Buffers one attempt's chunks and ignores emissions after completion or cancellation. */
    private static final class AttemptChunks {
        private final BiConsumer<ToolUseBlock, ToolResultBlock> callback;
        private final List<Runnable> pending = new ArrayList<>();
        private boolean closed;

        private AttemptChunks(BiConsumer<ToolUseBlock, ToolResultBlock> callback) {
            this.callback = callback;
        }

        private synchronized void emit(ToolUseBlock use, ToolResultBlock chunk) {
            if (!closed) pending.add(() -> callback.accept(use, chunk));
        }

        private void replay() {
            List<Runnable> chunks;
            synchronized (this) {
                if (closed) return;
                closed = true;
                chunks = new ArrayList<>(pending);
                pending.clear();
            }
            chunks.forEach(Runnable::run);
        }

        private synchronized void discard() {
            closed = true;
            pending.clear();
        }
    }

    // ==================== Infrastructure Methods ====================

    private Mono<ToolResultBlock> applyScheduling(Mono<ToolResultBlock> execution) {
        if (executorService == null) {
            return execution.subscribeOn(Schedulers.boundedElastic());
        }
        return execution.subscribeOn(Schedulers.fromExecutor(executorService));
    }

    private Mono<ToolResultBlock> applyTimeout(
            Mono<ToolResultBlock> execution,
            ExecutionConfig config,
            ToolUseBlock toolCall,
            ToolRequestConfig requestConfig) {
        if (config == null || config.getTimeout() == null) {
            return execution;
        }
        AgentTool tool = resolveTool(toolCall.getName(), requestConfig);
        if (tool != null && tool.isTimeoutManaged()) {
            return execution;
        }

        Duration timeout = config.getTimeout();
        logger.debug("Applied timeout: {} for tool: {}", timeout, toolCall.getName());

        return execution.timeout(
                timeout,
                Mono.error(new TimeoutException("Tool execution timeout after " + timeout)));
    }

    private Mono<ToolResultBlock> applyRetry(
            Mono<ToolResultBlock> execution, ExecutionConfig config, ToolUseBlock toolCall) {
        if (config == null || config.getMaxAttempts() == null || config.getMaxAttempts() <= 1) {
            return execution;
        }

        Integer maxAttempts = config.getMaxAttempts();
        Duration initialBackoff =
                config.getInitialBackoff() != null
                        ? config.getInitialBackoff()
                        : Duration.ofSeconds(1);
        Duration maxBackoff =
                config.getMaxBackoff() != null ? config.getMaxBackoff() : Duration.ofSeconds(10);
        Predicate<Throwable> retryOn =
                config.getRetryOn() != null
                        ? config.getRetryOn()
                        : ExecutionConfig.RETRYABLE_ERRORS;

        Retry retrySpec =
                Retry.backoff(maxAttempts - 1, initialBackoff)
                        .maxBackoff(maxBackoff)
                        .jitter(0.5)
                        .filter(
                                error ->
                                        !ActionObservationException.causedBy(error)
                                                && !JournalException.causedBy(error)
                                                && retryOn.test(error))
                        .onRetryExhaustedThrow((spec, signal) -> signal.failure())
                        .doBeforeRetry(
                                signal ->
                                        logger.warn(
                                                "Retrying tool call '{}' (attempt {}/{}) due to:"
                                                    + " {}. The previous attempt is cancelled and"
                                                    + " may still be consuming resources.",
                                                toolCall.getName(),
                                                signal.totalRetriesInARow() + 1,
                                                maxAttempts - 1,
                                                signal.failure().getMessage(),
                                                signal.failure()));

        logger.debug(
                "Applied retry config: maxAttempts={} for tool: {}",
                maxAttempts,
                toolCall.getName());

        return execution.retryWhen(retrySpec);
    }

    /**
     * Race tool execution against the global shutdown timeout signal.
     * When the signal fires, the tool Mono is cancelled and an error is emitted,
     * which flows through {@code onErrorResume} into a normal {@code ToolResultBlock.error}.
     */
    private Mono<ToolResultBlock> applyShutdownGuard(Mono<ToolResultBlock> execution) {
        Mono<ToolResultBlock> shutdownGuard =
                GracefulShutdownManager.getInstance()
                        .getShutdownTimeoutSignal()
                        .then(
                                Mono.error(
                                        new RuntimeException(
                                                "Tool execution timeout due to system graceful"
                                                        + " shutdown.")));
        return Mono.firstWithSignal(execution, shutdownGuard);
    }
}
