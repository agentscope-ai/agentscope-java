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
package io.agentscope.core;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.agent.AgentBase;
import io.agentscope.core.agent.AgentExecutionHost;
import io.agentscope.core.agent.AgentExecutionPosition;
import io.agentscope.core.agent.AgentRun;
import io.agentscope.core.agent.CapabilityResolver;
import io.agentscope.core.agent.CapabilitySurface;
import io.agentscope.core.agent.Event;
import io.agentscope.core.agent.ExecutionIdentity;
import io.agentscope.core.agent.RunControl;
import io.agentscope.core.agent.RunOutcome;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.StreamOptions;
import io.agentscope.core.agent.SubagentEventBus;
import io.agentscope.core.agent.ThreadKey;
import io.agentscope.core.agent.accumulator.ReasoningContext;
import io.agentscope.core.agent.config.FailoverListener;
import io.agentscope.core.agent.config.ModelConfig;
import io.agentscope.core.agent.config.ReactConfig;
import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentEventEmitter;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.AgentStartEvent;
import io.agentscope.core.event.AllToolsDeniedEvent;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.event.ExceedMaxItersEvent;
import io.agentscope.core.event.ExternalExecutionResultEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.event.ModelCallStartEvent;
import io.agentscope.core.event.RequestStopEvent;
import io.agentscope.core.event.RequireExternalExecutionEvent;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.TextBlockEndEvent;
import io.agentscope.core.event.TextBlockStartEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockEndEvent;
import io.agentscope.core.event.ThinkingBlockStartEvent;
import io.agentscope.core.event.ToolCallDeltaEvent;
import io.agentscope.core.event.ToolCallEndEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolProgressEvent;
import io.agentscope.core.event.ToolResultDataDeltaEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultStartEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.event.UserConfirmResultEvent;
import io.agentscope.core.formatter.JsonSchema;
import io.agentscope.core.formatter.ResponseFormat;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.LegacyHookDispatcher;
import io.agentscope.core.hook.PostActingEvent;
import io.agentscope.core.interruption.InterruptContext;
import io.agentscope.core.interruption.InterruptControl;
import io.agentscope.core.interruption.InterruptSource;
import io.agentscope.core.journal.InvocationRecorder;
import io.agentscope.core.journal.JournalException;
import io.agentscope.core.journal.JournalExportSink;
import io.agentscope.core.journal.JournalSchedulers;
import io.agentscope.core.journal.ModelInvocation;
import io.agentscope.core.journal.RecordedModels;
import io.agentscope.core.journal.ThreadJournal;
import io.agentscope.core.journal.ThreadJournalStore;
import io.agentscope.core.journal.ThreadStateAccess;
import io.agentscope.core.memory.AgentStateMemoryView;
import io.agentscope.core.memory.LongTermMemory;
import io.agentscope.core.memory.LongTermMemoryMode;
import io.agentscope.core.memory.LongTermMemoryTools;
import io.agentscope.core.memory.Memory;
import io.agentscope.core.memory.StaticLongTermMemoryHook;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.SystemMessage;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolCallState;
import io.agentscope.core.message.ToolErrorKind;
import io.agentscope.core.message.ToolErrorMetadata;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultMessage;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.ActivePointsResolver;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.FinishReason;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.MiddlewareChain;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.middleware.ModelRequestPreparer;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.middleware.TaskReminderMiddleware;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelRegistry;
import io.agentscope.core.model.ModelSchedulers;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.observation.ActionObservationException;
import io.agentscope.core.observation.ActionObservations;
import io.agentscope.core.observation.ActionObserver;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionEngine;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.rag.GenericRAGHook;
import io.agentscope.core.rag.Knowledge;
import io.agentscope.core.rag.KnowledgeRetrievalTools;
import io.agentscope.core.rag.RAGMode;
import io.agentscope.core.rag.model.Document;
import io.agentscope.core.rag.model.RetrieveConfig;
import io.agentscope.core.shutdown.AgentShuttingDownException;
import io.agentscope.core.shutdown.GracefulShutdownManager;
import io.agentscope.core.shutdown.GracefulShutdownMiddleware;
import io.agentscope.core.shutdown.PartialReasoningPolicy;
import io.agentscope.core.skill.DynamicSkillMiddleware;
import io.agentscope.core.skill.SkillBox;
import io.agentscope.core.skill.SkillFilter;
import io.agentscope.core.skill.SkillHook;
import io.agentscope.core.skill.repository.AgentSkillRepository;
import io.agentscope.core.skill.util.SkillUtil;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.ConcurrentSessionModificationException;
import io.agentscope.core.state.ConflictPolicy;
import io.agentscope.core.state.Task;
import io.agentscope.core.state.ToolContextState;
import io.agentscope.core.state.VersionedState;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.ToolExecutionCallback;
import io.agentscope.core.tool.ToolExecutionContext;
import io.agentscope.core.tool.ToolRequestConfig;
import io.agentscope.core.tool.ToolResultMessageBuilder;
import io.agentscope.core.tool.ToolValidator;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.builtin.RequirementTools;
import io.agentscope.core.tool.builtin.TodoTools;
import io.agentscope.core.util.ExceptionUtils;
import io.agentscope.core.util.JsonSchemaUtils;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.core.util.MessageUtils;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.Exceptions;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;
import reactor.util.context.ContextView;

/**
 * ReAct (Reasoning and Acting) Agent implementation.
 *
 * <p>ReAct is an agent design pattern that combines reasoning (thinking and planning) with acting
 * (tool execution) in an iterative loop. The agent alternates between these two phases until it
 * either completes the task or reaches the maximum iteration limit.
 *
 * <p><b>Key Features:</b>
 * <ul>
 *   <li><b>Reactive Streaming:</b> Uses Project Reactor for non-blocking execution
 *   <li><b>Hook System:</b> Extensible hooks for monitoring and intercepting agent execution
 *   <li><b>HITL Support:</b> Human-in-the-loop via stopAgent() in PostReasoningEvent/PostActingEvent
 *   <li><b>Structured Output:</b> per-call {@code generate_response} tool provides type-safe output
 * </ul>
 *
 * <p><b>Usage Example:</b>
 * <pre>{@code
 * import io.agentscope.extensions.model.dashscope.DashScopeChatModel;
 *
 * // Create a model (requires dependency: agentscope-extensions-model-dashscope)
 * DashScopeChatModel model = DashScopeChatModel.builder()
 *     .apiKey(System.getenv("DASHSCOPE_API_KEY"))
 *     .modelName("qwen-plus")
 *     .build();
 *
 * // Create a toolkit with tools
 * Toolkit toolkit = new Toolkit();
 * toolkit.registerObject(new MyToolClass());
 *
 * // Build the agent
 * ReActAgent agent = ReActAgent.builder()
 *     .name("Assistant")
 *     .sysPrompt("You are a helpful assistant.")
 *     .model(model)
 *     .toolkit(toolkit)
 *     .maxIters(10)
 *     .build();
 *
 * // Use the agent
 * Msg response = agent.call(Msg.builder()
 *     .name("user")
 *     .role(MsgRole.USER)
 *     .content(TextBlock.builder().text("What's the weather?").build())
 *     .build()).block();
 * }</pre>
 *
 * <p><b>Concurrency:</b> Calls sharing a {@code (userId, sessionId)} slot are serialized;
 * distinct slots can execute concurrently. Runtime contexts are passed through each call's
 * execution scope, middleware parameters, and tool parameters, never through a shared current
 * context accessor. Custom tools, hooks, and middlewares must also be safe for concurrent use.
 */
@SuppressWarnings("deprecation")
public class ReActAgent extends AgentBase implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ReActAgent.class);
    private static final GracefulShutdownManager shutdownManager =
            GracefulShutdownManager.getInstance();

    /** Tool name used for the per-call structured-output {@code generate_response} tool. */
    public static final String STRUCTURED_OUTPUT_TOOL_NAME = "generate_response";

    /**
     * @deprecated Permission HITL no longer uses a Reactor Sink. Confirm results are now
     *     delivered via a second {@code agent.call(msgs)} carrying a {@link ConfirmResult}
     *     payload — see {@code applyConfirmResults}. This constant is retained as a
     *     compile-time marker and will be removed in a future release.
     */
    @Deprecated
    public static final String CONFIRM_SINK_KEY = "io.agentscope.core.ReActAgent.confirmSink";

    // ==================== Core Dependencies ====================

    private final String sysPrompt;
    private final Model model;

    /**
     * Model identity string set by {@link Builder#model(String)} — a reference-style alternative
     * to the instance form, resolved once per run at run entry through {@link ModelRegistry}
     * (composite {@code contextId@modelId} or a plain registry string). {@code null} when the
     * agent was given a {@link Model} instance.
     */
    private final String modelIdentity;

    private final int maxIters;
    private final ExecutionConfig modelExecutionConfig;
    private final ExecutionConfig toolExecutionConfig;
    private final GenerateOptions generateOptions;

    /**
     * Resolves the per-request {@link CapabilitySurface} at each call entry and writes
     * it to the rc; null = no trimming. Server-side only, never sourced from the
     * caller-controlled ToolRequestConfig.
     */
    private final CapabilityResolver capabilityResolver;

    /**
     * Whether native structured-output responses are validated against the requested JSON Schema.
     * Enabled by default; {@link Builder#validateStructuredOutput(boolean)} can restore the
     * legacy trust-the-provider behavior.
     */
    private final boolean validateStructuredOutput;

    /**
     * Agent-owned toolkit (a deep copy made at {@code build()} time, isolated per agent instance).
     * Shared across this agent's concurrent calls; per-call structured-output tools are NOT
     * registered here — they live on the per-call {@link CallExecution} scope.
     */
    private final Toolkit toolkit;

    /** Default active groups captured after builder-time toolkit configuration is complete. */
    private final List<String> initialActiveToolGroups;

    /**
     * Builder-configured baseline {@link SkillFilter} for this agent's skill view. Never null —
     * an unset builder filter defaults to {@link SkillFilter#all()}. This is the baseline the
     * skill middlewares apply; per-call overlays supplied via the {@link RuntimeContext} compose
     * on top of it.
     */
    private final SkillFilter skillFilter;

    /** Builder-configured stable directory for skill materialisation; {@code null} when unset. */
    private final Path skillWorkDir;

    private final ToolExecutionContext toolExecutionContext;

    private final List<MiddlewareBase> middlewares;
    private final ModelRequestPreparer modelRequestPreparer;
    private final ActionObserver actionObserver;

    /**
     * Per-extension-point participants, grouped once at construction from {@link #middlewares}
     * (stable filter, onion order preserved). Immutable and shared across concurrent calls;
     * later {@link MiddlewareBase#activePoints()} changes have no effect.
     */
    private final Map<MiddlewareBase.ExtensionPoint, List<MiddlewareBase>> groupedMiddlewares;

    private final boolean enablePendingToolRecovery;
    private final boolean taskListEnabled;
    private final int maxIncompleteTaskContinuations;

    // ==================== Persistence ====================

    private final AgentStateStore stateStore;

    /**
     * Policy applied when an optimistic-concurrency save of {@code agent_state} conflicts.
     * Defaults to {@link ConflictPolicy#OVERWRITE} (legacy last-writer-wins).
     */
    private final ConflictPolicy conflictPolicy;

    /**
     * Builder-time fallback {@code sessionId}, used only when a call does not supply a
     * {@code sessionId} via its {@link RuntimeContext}. Each call still picks its own active slot
     * (see {@link #activateSlotForContext(RuntimeContext)}); this is only the fallback when RC
     * carries no per-call session identity.
     */
    private final String defaultSessionId;

    /**
     * Builder-time permission template, applied to every freshly-created slot. Nullable.
     */
    private final PermissionContextState initialPermissionContext;

    /**
     * Slots that have already applied this agent's {@link #initialPermissionContext}. The context
     * replaces the slot's persisted context once, when the slot is first activated by this agent.
     */
    private final Set<String> permissionContextAppliedSlots = ConcurrentHashMap.newKeySet();

    // ==================== 2.0 Core Fields ====================

    /** Cache of state per {@code (userId, sessionId)} slot key. */
    private final ConcurrentHashMap<String, AgentState> stateCache = new ConcurrentHashMap<>();

    /** Detached working copies for the compatibility get/mutate/save API; never execution state. */
    private final ConcurrentHashMap<String, ThreadStateAccess.Snapshot> nativeStateCopies =
            new ConcurrentHashMap<>();

    /**
     * Optimistic-concurrency version observed for each slot (parallel to {@link #stateCache}).
     * Updated on load and on successful CAS save. Absent entries mean {@link
     * AgentStateStore#UNVERSIONED}.
     */
    private final ConcurrentHashMap<String, Long> slotVersions = new ConcurrentHashMap<>();

    /** Count of CAS conflicts observed during agent_state saves (metric / diagnostics). */
    private final AtomicLong stateConflictCount = new AtomicLong();

    /**
     * Per-slot permission engine cache: runtime-added ASK rules accumulate within the owning
     * slot rather than leaking across users / sessions.
     */
    private final ConcurrentHashMap<String, PermissionEngine> permissionEngineCache =
            new ConcurrentHashMap<>();

    private final ModelConfig modelConfig;
    private final ReactConfig reactConfig;

    /**
     * Reactor Context key carrying the {@code streamEvents} event sink into the underlying
     * {@code call()} subscription. The sink is read in {@link #doCall(List)} and bound to the
     * freshly-built {@link CallExecution#eventSink} for that subscription, so concurrent
     * {@code streamEvents} invocations on one agent each carry their own sink (no shared instance
     * field, no race).
     */
    private static final String EVENT_SINK_KEY = "io.agentscope.core.ReActAgent.eventSink";

    /**
     * Call-scoped mutable latch shared between a {@link CallExecution}'s {@code rc} and any
     * derived tool-execution {@link RuntimeContext} created via {@link
     * #buildMergedRuntimeContext(RuntimeContext)}. Monotonic within a single call so a suppression
     * raised by a tool or wrap-up middleware remains in effect for the rest of that call.
     */
    private static final class ContinuationSuppression {
        private final AtomicBoolean suppressed = new AtomicBoolean();

        void suppress() {
            suppressed.set(true);
        }

        boolean isSuppressed() {
            return suppressed.get();
        }
    }

    /**
     * Suppresses automatic incomplete-task continuation nudges for the remainder of the current
     * agent call. Safe to invoke from middlewares ({@code onAgent}, {@code onReasoning}, {@code
     * onModelCall}, {@code onActing}) and tools (including when tool execution runs against a
     * derived {@link RuntimeContext} copy).
     *
     * @param ctx the active call's runtime context; ignored when {@code null}
     */
    public static void suppressIncompleteTaskContinuation(RuntimeContext ctx) {
        if (ctx == null) {
            return;
        }
        ContinuationSuppression latch = ctx.get(ContinuationSuppression.class);
        if (latch != null) {
            latch.suppress();
        } else {
            ContinuationSuppression created = new ContinuationSuppression();
            created.suppress();
            ctx.put(ContinuationSuppression.class, created);
        }
    }

    private boolean isIncompleteTaskContinuationEnabled() {
        return maxIncompleteTaskContinuations > 0
                && (taskListEnabled || toolkit.getTool("todo_write") != null);
    }

    private static boolean isExecutedToolResult(ToolResultBlock result) {
        if (result == null || result.getState() == ToolResultState.DENIED) {
            return false;
        }
        Object errorKind = result.getMetadata().get(ToolErrorMetadata.METADATA_ERROR_KIND);
        return !ToolErrorKind.NOT_FOUND.getValue().equals(errorKind)
                && !ToolErrorKind.PERMISSION_DENIED.getValue().equals(errorKind);
    }

    /** Synthetic reminder injected when looping back to reasoning for an empty final response. */
    private static final String EMPTY_RESPONSE_REMINDER_TEXT =
            "<system-reminder>Your previous reply had empty content - the full answer was written"
                    + " to the reasoning channel only. Reply again and write the final answer into"
                    + " the content channel.</system-reminder>";

    @SuppressWarnings("deprecation")
    private final LegacyHookDispatcher hookDispatcher;

    // ==================== Constructor ====================

    /** Read-only open: does not acquire ownership, run repair, or dispatch work. */
    public ThreadJournal threadJournal(RuntimeContext context) {
        if (!journalEnabled()) throw new IllegalStateException("Native Thread journal is disabled");
        RuntimeContext rc = stateContext(context);
        return threadJournalStore.open(threadKey(rc), rc);
    }

    public ThreadKey threadKey(RuntimeContext context) {
        RuntimeContext rc = stateContext(context);
        return new ThreadKey(rc.getUserId(), journalAgentId, rc.getSessionId(), rc.getThreadId());
    }

    public boolean journalEnabled() {
        return threadJournalStore != null && journalEnabled;
    }

    private final boolean journalEnabled;
    private final ThreadJournalStore threadJournalStore;
    private final String journalAgentId;

    private ReActAgent(Builder builder, Toolkit agentToolkit) {
        super(builder.name, builder.description, new ArrayList<>(builder.hooks), builder.agentId);

        this.toolkit = agentToolkit != null ? agentToolkit : new Toolkit();
        this.initialActiveToolGroups = List.copyOf(this.toolkit.getActiveGroups());
        this.skillFilter = builder.skillFilter != null ? builder.skillFilter : SkillFilter.all();
        this.skillWorkDir = builder.skillWorkDir;
        this.sysPrompt = builder.sysPrompt;
        this.model = builder.model;
        this.modelIdentity = builder.modelIdentity;
        this.maxIters = builder.maxIters;
        this.modelExecutionConfig = builder.modelExecutionConfig;
        this.toolExecutionConfig = builder.toolExecutionConfig;
        this.generateOptions = builder.generateOptions;
        this.capabilityResolver = builder.capabilityResolver;
        this.validateStructuredOutput = builder.validateStructuredOutput;
        this.toolExecutionContext = builder.toolExecutionContext;
        this.enablePendingToolRecovery = builder.enablePendingToolRecovery;
        this.taskListEnabled = builder.taskListEnabled;
        this.maxIncompleteTaskContinuations = builder.maxIncompleteTaskContinuations;
        List<MiddlewareBase> mws = new ArrayList<>();
        mws.add(new GracefulShutdownMiddleware(shutdownManager));
        mws.addAll(builder.middlewares);
        this.middlewares = List.copyOf(mws);
        this.modelRequestPreparer = builder.modelRequestPreparer;
        this.actionObserver = builder.actionObserver;
        this.groupedMiddlewares = ActivePointsResolver.groupByPoint(this.middlewares);
        DynamicSkillMiddleware.validatePromptMiddlewares(
                groupedMiddlewares.getOrDefault(
                        MiddlewareBase.ExtensionPoint.ON_SYSTEM_PROMPT, List.of()));

        this.stateStore = builder.stateStore;
        this.threadJournalStore = builder.threadJournalStore;
        this.journalEnabled = builder.journalEnabled;
        this.journalAgentId =
                builder.journalAgentId != null
                        ? builder.journalAgentId
                        : (getName() != null && !getName().isBlank() ? getName() : getAgentId());
        this.conflictPolicy =
                builder.conflictPolicy != null ? builder.conflictPolicy : ConflictPolicy.OVERWRITE;
        this.defaultSessionId =
                builder.defaultSessionId != null && !builder.defaultSessionId.isBlank()
                        ? builder.defaultSessionId
                        : (builder.name != null ? builder.name : "ReActAgent");
        this.initialPermissionContext = builder.permissionContext;

        this.modelConfig = assembleModelConfig(builder);
        this.reactConfig = assembleReactConfig(builder);
        this.hookDispatcher = new LegacyHookDispatcher(this);

        if (this.stateStore != null && !journalEnabled()) {
            shutdownManager.bindStateSaver(
                    this,
                    // The saver receives the precise per-(userId, sessionId) AgentState bound to
                    // the interrupted request, so persist that session directly rather than the
                    // instance "last-active" CallExecution (which is wrong under concurrency).
                    // On CAS conflict the session was taken over elsewhere — log and skip
                    // overwrite.
                    agentState -> {
                        String uid = agentState.getUserId();
                        String sid = agentState.getSessionId();
                        ThreadKey key =
                                new ThreadKey(uid, journalAgentId, sid, agentState.getThreadId());
                        String slot = key.storagePath();
                        long expected =
                                slotVersions.getOrDefault(slot, AgentStateStore.UNVERSIONED);
                        long newVersion =
                                stateStore.saveIfVersion(
                                        uid,
                                        sid,
                                        key.stateEntry("agent_state"),
                                        agentState,
                                        expected);
                        if (newVersion == AgentStateStore.UNVERSIONED
                                && stateStore.supportsVersioning()
                                && expected != AgentStateStore.UNVERSIONED) {
                            stateConflictCount.incrementAndGet();
                            log.warn(
                                    "Shutdown state save skipped due to concurrent modification"
                                            + " (userId={}, sessionId={}, expectedVersion={})",
                                    uid,
                                    sid,
                                    expected);
                        } else if (newVersion != AgentStateStore.UNVERSIONED) {
                            slotVersions.put(slot, newVersion);
                        }
                    });
        }
    }

    /** Canonical execution/cache address; public identity fields remain unchanged. */
    private String slotKey(RuntimeContext context) {
        return threadKey(context).storagePath();
    }

    private String slotKey(String userId, String sessionId) {
        return slotKey(stateContext(userId, sessionId));
    }

    /**
     * Loads the standalone state-store entry, or creates a fresh state. Older v1 session keys
     * require an explicit migration and are not consulted during normal activation.
     *
     * @return state paired with the store version ({@code 0} when absent on a versioning backend,
     *     {@link AgentStateStore#UNVERSIONED} when the backend does not version)
     */
    private static VersionedState<AgentState> loadOrCreateAgentStateForSlot(
            AgentStateStore stateStore,
            ThreadKey key,
            String storeUserId,
            String storeSessionId,
            PermissionContextState permCtx,
            List<String> initialActiveToolGroups) {
        AgentState fresh = freshState(permCtx, key, initialActiveToolGroups);
        if (stateStore == null) return new VersionedState<>(fresh, AgentStateStore.UNVERSIONED);
        VersionedState<AgentState> versioned =
                loadStoredAgentState(stateStore, key, storeUserId, storeSessionId);
        if (versioned.isPresent()) {
            return versioned;
        }
        return new VersionedState<>(
                fresh, stateStore.supportsVersioning() ? 0L : AgentStateStore.UNVERSIONED);
    }

    /** Reads state written by 2.0 without manufacturing a fresh value when it is absent. */
    private static VersionedState<AgentState> loadStoredAgentState(
            AgentStateStore stateStore, ThreadKey key, String storeUserId, String storeSessionId) {
        if (stateStore == null) return new VersionedState<>(null, AgentStateStore.UNVERSIONED);
        VersionedState<AgentState> versioned =
                stateStore.getVersioned(
                        storeUserId,
                        storeSessionId,
                        key.stateEntry("agent_state"),
                        AgentState.class);
        if (versioned.isPresent()) {
            return new VersionedState<>(
                    bindStateIdentity(key, versioned.value()), versioned.version());
        }
        return versioned;
    }

    /** Main-Thread state-store keys predate embedded identity; the store address is authoritative. */
    private static AgentState bindStateIdentity(ThreadKey key, AgentState state) {
        if (Objects.equals(key.userId(), state.getUserId())
                && key.sessionId().equals(state.getSessionId())
                && key.threadId().equals(state.getThreadId())) return state;
        if (!key.isMain())
            throw new IllegalStateException("Stored AgentState belongs to a different Thread");
        return AgentState.builder()
                .userId(key.userId())
                .sessionId(key.sessionId())
                .threadId(key.threadId())
                .summary(state.getSummary())
                .context(state.getContext())
                .replyId(state.getReplyId())
                .curIter(state.getCurIter())
                .shutdownInterrupted(state.isShutdownInterrupted())
                .permissionContext(state.getPermissionContext())
                .toolContext(state.getToolContext())
                .tasksContext(state.getTasksContext())
                .planModeContext(state.getPlanModeContext())
                .finalAnswerRetry(state.getFinalAnswerRetry())
                .build();
    }

    private static void validateStateIdentity(ThreadKey key, AgentState state) {
        if (!Objects.equals(key.userId(), state.getUserId())
                || !key.sessionId().equals(state.getSessionId())
                || !key.threadId().equals(state.getThreadId()))
            throw new IllegalStateException("Stored AgentState belongs to a different Thread");
    }

    private static AgentState freshState(
            PermissionContextState permCtx, ThreadKey key, List<String> initialActiveToolGroups) {
        AgentState.Builder asb =
                AgentState.builder()
                        .sessionId(key.sessionId())
                        .threadId(key.threadId())
                        .userId(key.userId());
        if (permCtx != null) asb.permissionContext(permCtx);
        ToolContextState.Builder toolContext = ToolContextState.builder();
        if (initialActiveToolGroups != null)
            initialActiveToolGroups.forEach(toolContext::addActivatedGroup);
        return asb.toolContext(toolContext.build()).build();
    }

    /**
     * Persist the current {@link AgentState} via the configured {@link AgentStateStore}, or {@code
     * Mono.empty()} when no AgentStateStore was provided. Uses optimistic concurrency when the
     * store supports versioning.
     */
    private Mono<Void> saveStateToSession(CallExecution scope) {
        InvocationRecorder recorder = InvocationRecorder.from(scope.rc);
        // The journal, when configured, is authoritative even if its file mirror fails.
        Mono<Void> primary =
                recorder == null
                        ? saveStoredState(scope)
                        : recorder.checkpoint(scope.state, "state_save");
        if (recorder != null && scope.replyApplied && !scope.replyCommitted.get()) {
            // Journal commits outlive a disconnected subscriber. Observe that specific
            // checkpoint even if a subsequent run/end write fails during cleanup.
            primary = primary.doOnSuccess(ignored -> scope.acknowledgeReply()).cache();
        }
        Mono<Void> saved = primary.doOnSuccess(ignored -> scope.stateSaved());
        return recorder == null ? saved : saved.then(mirrorMainThreadState(scope));
    }

    /** Keeps the AgentScope 2.0 state slot readable after a committed main-Thread checkpoint. */
    private Mono<Void> mirrorMainThreadState(CallExecution scope) {
        ThreadKey key = threadKey(scope.rc);
        if (!usesStandaloneMainStateStore(scope.rc, key)) return Mono.empty();
        return Mono.<Void>fromRunnable(
                        () -> {
                            long expected =
                                    scope.loadedVersion != AgentStateStore.UNVERSIONED
                                            ? scope.loadedVersion
                                            : slotVersions.getOrDefault(
                                                    key.storagePath(), AgentStateStore.UNVERSIONED);
                            long written =
                                    persistAgentStateCas(
                                            key,
                                            scope.userId,
                                            scope.sessionId,
                                            scope.state,
                                            expected,
                                            scope.loadedContextSize);
                            if (written != AgentStateStore.UNVERSIONED)
                                scope.loadedVersion = written;
                        })
                .subscribeOn(JournalSchedulers.commits());
    }

    private void mirrorMainThreadState(
            RuntimeContext context, AgentState state, long expectedVersion) {
        ThreadKey key = threadKey(context);
        if (!usesStandaloneMainStateStore(context, key)) return;
        persistAgentStateCas(
                key,
                context.getUserId(),
                key.sessionId(),
                state,
                expectedVersion,
                state.getContext().size());
    }

    private boolean usesStandaloneMainStateStore(RuntimeContext context, ThreadKey key) {
        return stateStore != null && key.isMain() && context.get(AgentExecutionHost.class) == null;
    }

    private Mono<Void> saveStoredState(CallExecution scope) {
        if (stateStore == null) {
            return Mono.empty();
        }
        return Mono.<Void>fromRunnable(
                        () -> {
                            CompletableFuture<Void> write = scope.beginStateWrite();
                            if (write == null) {
                                // The call was cancelled before this write started; a cancelled
                                // call no longer owns the session. Never signal a successful
                                // checkpoint for a write that did not happen.
                                throw new CancellationException("Session write cancelled");
                            }
                            try {
                                persistCallState(scope);
                                // The subscriber can disconnect while the store is writing.
                                // Its successful write still consumes the original request.
                                scope.acknowledgeReply();
                            } finally {
                                write.complete(null);
                            }
                        })
                .subscribeOn(ModelSchedulers.requests());
    }

    private void persistCallState(CallExecution scope) {
        long version =
                persistAgentStateCas(
                        threadKey(scope.rc),
                        scope.userId,
                        scope.sessionId,
                        scope.state,
                        scope.loadedVersion,
                        scope.loadedContextSize);
        if (version != AgentStateStore.UNVERSIONED) scope.loadedVersion = version;
        scope.loadedContextSize = scope.state.getContext().size();
    }

    /**
     * Persist the safe conversation state accumulated before a failed call and rethrow the original
     * failure. Incomplete model chunks are only held by the per-iteration accumulator, so they are
     * deliberately not added to {@link AgentState} or persisted here.
     *
     * <p>{@link InterruptedException} is intentionally skipped: an interrupt is already handled end
     * to end by {@link #handleInterrupt}, which first reconciles any dangling tool_use produced
     * during reasoning (synthesizing error results for pending tool calls) and only then persists.
     * Saving here would race ahead of that reconciliation and persist an inconsistent intermediate
     * state (a tool_use with no matching tool result), so the interrupt is allowed to propagate
     * untouched.
     */
    private <T> Mono<T> saveStateAfterCallFailure(CallExecution scope, Throwable callFailure) {
        if (ExceptionUtils.containsInterruptedException(callFailure)) {
            return Mono.error(callFailure);
        }
        // A failed call ends its turn; a host pause is a suspension and keeps it.
        if (!(callFailure instanceof AgentExecutionHost.Paused)) {
            if (scope.replyApplied || (scope.replyAccepted != null && scope.currentBatch != null)) {
                scope.reconcileResumedTools();
            }
            scope.state.setFinalAnswerRetry(null);
        }
        return saveStateToSession(scope)
                .onErrorResume(
                        saveFailure -> {
                            if (saveFailure != callFailure) {
                                callFailure.addSuppressed(saveFailure);
                            }
                            log.warn(
                                    "Failed to persist agent state after a call failure; preserving"
                                            + " the original failure",
                                    saveFailure);
                            return Mono.empty();
                        })
                .then(Mono.error(callFailure));
    }

    /**
     * CAS-aware persist of {@code agent_state}. Applies {@link #conflictPolicy} on conflict.
     *
     * @return the new store version, or {@link AgentStateStore#UNVERSIONED} when the backend does
     *     not version
     */
    private long persistAgentStateCas(
            ThreadKey key,
            String storeUserId,
            String storeSessionId,
            AgentState toSave,
            long expectedVersion,
            int loadedContextSize) {
        validateStateIdentity(key, toSave);
        String userId = storeUserId;
        String sessionId = storeSessionId;
        String slot = key.storagePath();
        String entry = key.stateEntry("agent_state");
        if (!stateStore.supportsVersioning() || expectedVersion == AgentStateStore.UNVERSIONED) {
            if (stateStore.supportsVersioning()) {
                // Unconditional write through the versioning API: the store returns the
                // version assigned to THIS write (JDBC #3220, in-memory likewise), so
                // slotVersions can no longer capture a concurrent writer's version between
                // the write and a separate version read.
                long written =
                        stateStore.saveIfVersion(
                                userId, sessionId, entry, toSave, AgentStateStore.UNVERSIONED);
                if (written != AgentStateStore.UNVERSIONED) {
                    slotVersions.put(slot, written);
                    return written;
                }
                // Defensive only: a versioning backend returning UNVERSIONED for an
                // unconditional write violates the AgentStateStore contract.
                stateStore.save(userId, sessionId, entry, toSave);
            } else {
                stateStore.save(userId, sessionId, entry, toSave);
            }
            return AgentStateStore.UNVERSIONED;
        }

        long newVersion =
                stateStore.saveIfVersion(userId, sessionId, entry, toSave, expectedVersion);
        if (newVersion != AgentStateStore.UNVERSIONED) {
            slotVersions.put(slot, newVersion);
            return newVersion;
        }

        stateConflictCount.incrementAndGet();
        switch (conflictPolicy) {
            case OVERWRITE -> {
                long overwritten =
                        stateStore.saveIfVersion(
                                userId, sessionId, entry, toSave, AgentStateStore.UNVERSIONED);
                if (overwritten != AgentStateStore.UNVERSIONED) {
                    slotVersions.put(slot, overwritten);
                    log.warn(
                            "agent_state CAS conflict — OVERWRITE applied"
                                    + " (userId={}, sessionId={}, expectedVersion={})",
                            userId,
                            sessionId,
                            expectedVersion);
                    return overwritten;
                }
                stateStore.save(userId, sessionId, entry, toSave);
                log.warn(
                        "agent_state CAS conflict — OVERWRITE applied"
                                + " (userId={}, sessionId={}, expectedVersion={})",
                        userId,
                        sessionId,
                        expectedVersion);
                return AgentStateStore.UNVERSIONED;
            }
            case FAIL ->
                    throw new ConcurrentSessionModificationException(
                            userId, sessionId, entry, expectedVersion);
            case APPEND_MERGE -> {
                VersionedState<AgentState> latest =
                        stateStore.getVersioned(userId, sessionId, entry, AgentState.class);
                AgentState baseline =
                        latest.isPresent()
                                ? latest.value()
                                : freshState(
                                        initialPermissionContext, key, initialActiveToolGroups);
                validateStateIdentity(key, baseline);
                List<Msg> local = toSave.getContext();
                if (loadedContextSize >= 0 && loadedContextSize < local.size()) {
                    List<Msg> appended = local.subList(loadedContextSize, local.size());
                    baseline.contextMutable().addAll(appended);
                }
                baseline.setPermissionContext(toSave.getPermissionContext());
                // The running call's pending retry transcript goes with its messages.
                baseline.setFinalAnswerRetry(toSave.getFinalAnswerRetry());
                long merged =
                        stateStore.saveIfVersion(
                                userId, sessionId, entry, baseline, latest.version());
                if (merged == AgentStateStore.UNVERSIONED) {
                    throw new ConcurrentSessionModificationException(
                            userId, sessionId, entry, latest.version());
                }
                // A later checkpoint in this execution must retain the merged history,
                // rather than overwriting it with the pre-merge local context.
                List<Msg> mergedContext = List.copyOf(baseline.getContext());
                toSave.contextMutable().clear();
                toSave.contextMutable().addAll(mergedContext);
                slotVersions.put(slot, merged);
                stateCache.put(slot, baseline);
                log.info(
                        "agent_state CAS conflict — APPEND_MERGE succeeded"
                                + " (userId={}, sessionId={})",
                        userId,
                        sessionId);
                return merged;
            }
            default ->
                    throw new IllegalStateException("Unknown conflict policy: " + conflictPolicy);
        }
    }

    /**
     * Per-call slot activation. Reads {@code (userId, sessionId)} from the given RuntimeContext
     * (falling back to {@link #defaultSessionId} when absent), and atomically swaps the active
     * {@code #state} + {@code #permissionEngine} to that slot's cached entries.
     *
     * <p>When a {@link AgentStateStore} is configured the state is always reloaded from the store
     * at the beginning of each call so that distributed deployments (where the same sessionId may
     * drift across machines) see the latest persisted state rather than a stale local cache entry.
     * The per-call cost of one store read is negligible compared to the LLM round-trip.
     *
     * <p>Safe to call from {@code beforeAgentExecution} only — caller must hold the
     * {@code AgentBase.acquireExecution} lock.
     */
    private CallExecution activateSlotForContext(RuntimeContext ctx) {
        RuntimeContext context = ctx == null ? stateContext((RuntimeContext) null) : ctx;
        ThreadKey key = threadKey(context);
        String slot = key.storagePath();
        AgentState loaded;
        long loadedVersion = AgentStateStore.UNVERSIONED;
        InvocationRecorder activeRecorder = InvocationRecorder.from(context);
        if (activeRecorder != null) {
            loaded = activeRecorder.initial().restore();
            if (usesStandaloneMainStateStore(context, key)) {
                VersionedState<AgentState> stored =
                        loadStoredAgentState(stateStore, key, context.getUserId(), key.sessionId());
                loadedVersion = stored.version();
                slotVersions.put(slot, loadedVersion);
                if (loaded == null && stored.isPresent()) {
                    loaded = stored.value();
                    activeRecorder.importBaseline(
                            loaded, "agentscope-2.0-agent-state", stored.version());
                }
            }
            if (loaded == null)
                loaded = freshState(initialPermissionContext, key, initialActiveToolGroups);
            validateStateIdentity(key, loaded);
        } else if (stateStore != null) {
            VersionedState<AgentState> versioned =
                    loadOrCreateAgentStateForSlot(
                            stateStore,
                            key,
                            context.getUserId(),
                            key.sessionId(),
                            initialPermissionContext,
                            initialActiveToolGroups);
            loaded = versioned.value();
            loadedVersion = versioned.version();
            stateCache.put(slot, loaded);
            slotVersions.put(slot, loadedVersion);
        } else {
            loaded =
                    stateCache.computeIfAbsent(
                            slot,
                            ignored ->
                                    freshState(
                                            initialPermissionContext,
                                            key,
                                            initialActiveToolGroups));
        }
        final AgentState resolvedState = loaded;
        boolean applyInitialPermissionContext =
                initialPermissionContext != null && permissionContextAppliedSlots.add(slot);
        PermissionContextState effectivePermissionContext =
                applyInitialPermissionContext
                        ? initialPermissionContext
                        : resolvedState.getPermissionContext();
        if (applyInitialPermissionContext) {
            resolvedState.setPermissionContext(effectivePermissionContext);
        }
        PermissionEngine loadedEngine;
        if (stateStore != null || activeRecorder != null) {
            loadedEngine = new PermissionEngine(effectivePermissionContext);
            permissionEngineCache.put(slot, loadedEngine);
        } else {
            loadedEngine =
                    permissionEngineCache.computeIfAbsent(
                            slot, k -> new PermissionEngine(effectivePermissionContext));
        }
        return new CallExecution(
                loaded, loadedEngine, context.getUserId(), key.sessionId(), loadedVersion);
    }

    // ==================== Config assembly helpers ====================

    private static ModelConfig assembleModelConfig(Builder b) {
        int retries = b.flatMaxRetries != null ? b.flatMaxRetries : ModelConfig.DEFAULT_MAX_RETRIES;
        return new ModelConfig(retries, b.flatFallbackModel, b.flatFailoverListener);
    }

    private static ReactConfig assembleReactConfig(Builder b) {
        boolean stop =
                b.flatStopOnReject != null
                        ? b.flatStopOnReject
                        : ReactConfig.DEFAULT_STOP_ON_REJECT;
        return new ReactConfig(b.maxIters, stop);
    }

    // ==================== RuntimeContext ====================

    @Override
    protected Object callSerializationKey(RuntimeContext rc) {
        // One invocation at a time per Agent Thread, independently of sibling Threads.
        return slotKey(rc);
    }

    @Override
    protected Mono<Object> acquireCallExecution(
            List<Msg> msgs, RuntimeContext rc, RunControl control) {
        if (threadJournalStore == null || !journalEnabled) {
            if (rc != null && rc.get(ModelInvocation.class) != null)
                return Mono.error(
                        new JournalException("Model invocation hosts require a Thread journal"));
            return super.acquireCallExecution(msgs, rc, control);
        }
        // A subscriber can cancel after the recorder is created, which already holds the writer
        // lease. `usingWhen` has no scope to release until this Mono emits, so the lease would
        // stay taken until it expires and the next call on the same session is rejected. Remember
        // the cancellation and close the recorder once it exists — both when the cancel lands
        // before this Mono emits and when it lands while the first journal write is in flight.
        return Mono.defer(
                () -> {
                    AtomicBoolean cancelled = new AtomicBoolean();
                    var host = rc == null ? null : rc.get(AgentExecutionHost.class);
                    Callable<Object> acquire =
                            () -> {
                                RuntimeContext callContext =
                                        rc == null
                                                ? RuntimeContext.empty()
                                                : RuntimeContext.builder(rc).build();
                                InvocationRecorder recorder =
                                        new InvocationRecorder(
                                                threadJournalStore.open(
                                                        threadKey(callContext), callContext),
                                                callContext.getTurnId(),
                                                control.runId(),
                                                (JournalExportSink)
                                                        callContext.get(
                                                                JournalExportSink.CONTEXT_KEY));
                                callContext.put(InvocationRecorder.CONTEXT_KEY, recorder);
                                try {
                                    if (cancelled.get()) {
                                        cancelBeforeJournalStart(callContext);
                                        return null;
                                    }
                                    recorder.verifyModelContinuation(
                                            callContext.get(ModelInvocation.class) != null, msgs);
                                    var position = callContext.get(AgentExecutionPosition.class);
                                    if (position != null) {
                                        recorder.executionPosition(position);
                                    } else {
                                        callContext.put(
                                                AgentExecutionPosition.class,
                                                recorder.executionPosition());
                                    }
                                    if (callContext.get(InvocationRecorder.PARENT_KEY) != null)
                                        recorder.append(
                                                "subagent/linked",
                                                callContext.get(InvocationRecorder.PARENT_KEY));
                                    CallExecution acquired =
                                            (CallExecution)
                                                    beforeAgentExecution(
                                                            msgs, callContext, control);
                                    if (rc != null) rc.setAgentState(acquired.state);
                                    if (cancelled.get()) {
                                        cancelBeforeJournalStart(callContext);
                                        return null;
                                    }
                                    return (Object) acquired;
                                } catch (Throwable error) {
                                    closeFailedRecorder(callContext, error);
                                    throw error;
                                }
                            };
                    var preparation =
                            host != null && host.defersInvocationStart()
                                    ? host.blockingPreparation("journal.acquire.queue", acquire)
                                    : Mono.fromCallable(acquire)
                                            .subscribeOn(JournalSchedulers.commits());
                    return preparation
                            .doOnCancel(() -> cancelled.set(true))
                            .flatMap(
                                    scope -> {
                                        CallExecution ce = (CallExecution) scope;
                                        var recorder = InvocationRecorder.from(ce.rc);
                                        var start =
                                                host == null
                                                        ? recorder.start(msgs, ce.state)
                                                        : host.startInvocation(
                                                                recorder, msgs, ce.state);
                                        return start.thenReturn(scope)
                                                .doOnError(
                                                        error -> closeFailedRecorder(ce.rc, error))
                                                .doOnCancel(() -> cancelJournalStart(ce));
                                    })
                            .doOnDiscard(
                                    CallExecution.class,
                                    scope -> InvocationRecorder.from(scope.rc).close());
                });
    }

    /**
     * Same window as the acquisition start, one step earlier: the cancel lands after the
     * recorder exists but before the acquisition emits.
     */
    private void cancelBeforeJournalStart(RuntimeContext context) {
        closeFailedRecorder(
                context, new CancellationException("Call cancelled before session start"));
    }

    /**
     * Same window as the acquisition start, one step later: the cancel lands while the journal
     * is starting, before the resource has been emitted.
     */
    private void cancelJournalStart(CallExecution scope) {
        // The first journal flush may still hold the recorder monitor. Closing here would block
        // the cancelling thread (often an event loop), so use the journal commit scheduler.
        JournalSchedulers.commits()
                .schedule(
                        () ->
                                closeFailedRecorder(
                                        scope.rc,
                                        new CancellationException(
                                                "Call cancelled during journal startup")));
    }

    private void closeFailedRecorder(RuntimeContext context, Throwable error) {
        InvocationRecorder recorder = InvocationRecorder.from(context);
        try {
            if (recorder != null) recorder.close();
        } catch (Throwable cleanup) {
            error.addSuppressed(cleanup);
        }
    }

    @Override
    protected Mono<Void> releaseCallExecution(Object scope, String status) {
        if (!(scope instanceof CallExecution ce)) return Mono.empty();
        InvocationRecorder recorder = InvocationRecorder.from(ce.rc);
        if (!"cancelled".equals(status)) {
            return recorder == null ? Mono.empty() : recorder.finish(ce.state, status);
        }
        // Cancelling cannot abort a running state write. Keep the session gate until
        // it lands and we have accounted for any tools executed on this approval.
        return ce.closeStateWrites()
                .then(
                        Mono.defer(
                                () -> {
                                    // Native cancellation keeps its existing journal recovery
                                    // policy for dispatched tools whose outcome is unknown.
                                    boolean changed =
                                            ce.replyAccepted != null && ce.reconcileStoppedTools();
                                    if (recorder != null) return recorder.finish(ce.state, status);
                                    if (!changed || stateStore == null) return Mono.empty();
                                    return Mono.<Void>fromRunnable(() -> persistCallState(ce))
                                            .subscribeOn(ModelSchedulers.requests());
                                }))
                .doOnSuccess(ignored -> ce.acknowledgeReply());
    }

    @Override
    protected Object beforeAgentExecution(List<Msg> msgs, RuntimeContext rc, RunControl control) {
        RuntimeContext ctx = rc;
        if (ctx == null) {
            ctx = RuntimeContext.builder().runId(control.runId()).build();
        }
        // Per-call: resolve the (userId, sessionId) slot carried by the RuntimeContext (falling
        // back to the builder-time default when absent) and build a fresh per-call scope bound to
        // that slot's cached state / permissionEngine. The returned reference is the authoritative
        // per-call scope (carried on the Reactor Context); the instance field is only a
        // side-channel default for out-of-call accessors.
        CallExecution scope = activateSlotForContext(ctx);
        // Expose the call-scoped AgentState on the RuntimeContext so middlewares / tools resolve
        // the active session's state via rc.getAgentState() (call-scoped, concurrency-safe)
        // rather than agent.getAgentState() (not call-scoped under concurrency).
        ctx.setAgentState(scope.state);
        // State is ready: invoke the onAgentStateReady extension point while this call's input can
        // still be adjusted before it enters the pipeline (pre-call hooks, memory, reasoning).
        onAgentStateReady(ctx, scope.state, msgs);
        // Seed per-call state onto the active execution scope. The system message is initialised
        // by consumeSystemMsgAfterPreCall; the event sink (if any) is bound in doCall() from the
        // per-subscription Reactor Context carried by streamEvents.
        scope.rc = ctx;
        scope.executionIdentity =
                ctx.get(ExecutionIdentity.CONTEXT_KEY) instanceof ExecutionIdentity identity
                        ? identity
                        : new ExecutionIdentity(
                                threadKey(ctx).agentId(),
                                threadKey(ctx).sessionId(),
                                ctx.getThreadId(),
                                ctx.getTurnId(),
                                control.runId());
        // Per-call tool request config (immutable tool difference, external tools + merge mode).
        // The shared toolkit field is never copied and never mutated; the per-call difference is
        // carried on the scope's toolRequestConfig and composed with the shared toolkit on demand.
        ToolRequestConfig requestConfig = ctx.getToolRequestConfig();
        scope.toolRequestConfig = requestConfig != null ? requestConfig : ToolRequestConfig.NONE;
        scope.activeToolkit = this.toolkit;

        // ==== Grant layer: capability surface, resolved server-side at call entry ====
        // Independent of ToolRequestConfig (the caller-controlled external-tools channel);
        // runs before the system prompt is assembled so skill filtering already sees it.
        CapabilitySurface surface;
        if (capabilityResolver != null) {
            CapabilitySurface resolved;
            try {
                resolved = capabilityResolver.resolve(ctx, this);
            } catch (RuntimeException e) {
                // A throwing resolver is broken authorization infrastructure, not "no
                // grants": abort the call (the Mono.defer wrapper turns this into a
                // subscription-time error; run-control cleanup still runs). Developers
                // wanting graceful degradation catch inside their resolver and return
                // DENY_ALL themselves.
                log.error(
                        "CapabilityResolver failed; aborting the call (userId={}, agentId={})",
                        ctx.getUserId(),
                        getAgentId(),
                        e);
                throw e;
            }
            surface = resolved != null ? resolved : CapabilitySurface.ALLOW_ALL;
        } else {
            CapabilitySurface inherited = ctx.get(CapabilitySurface.class);
            // No resolver: default to ALLOW_ALL only when the rc has no surface; keep
            // inherited ones (sub-agents reuse the parent surface without re-resolving).
            surface = inherited != null ? inherited : CapabilitySurface.ALLOW_ALL;
        }
        // Materialize activateOnSkill-bound groups of granted skills into the grant set.
        // Idempotent: returns the same instance when nothing is added, so inherited
        // surfaces are reused by reference across toolkits with identical bindings.
        surface = expandSkillBoundGroups(surface, scope.activeToolkit);
        if (ctx.get(CapabilitySurface.class) != surface) {
            if (ctx.get(CapabilitySurface.class) != null) {
                // SubAgentTool passes the parent rc instance: writing in place would
                // pollute the parent chain. Write a derived copy and switch scope.rc
                // (from() copies all typed attributes).
                ctx = RuntimeContext.builder().from(ctx).build();
                scope.rc = ctx;
            }
            ctx.put(CapabilitySurface.class, surface);
        }

        if (isIncompleteTaskContinuationEnabled()) {
            ContinuationSuppression latch = ctx.get(ContinuationSuppression.class);
            if (latch == null) {
                latch = new ContinuationSuppression();
                ctx.put(ContinuationSuppression.class, latch);
            }
            scope.continuationSuppression = latch;
        }

        scope.systemMsg = null;
        scope.interruption = control.interruption();
        return scope;
    }

    /**
     * Materializes skill-bound tool groups into the grant set: every {@code
     * SkillToolGroup} bound (activateOnSkill) to a granted skill joins {@code
     * allowedToolGroups}. Mechanical enrichment done once at call entry — the surface
     * stays pure data and every gate keeps consuming only the query methods.
     *
     * <p>Idempotent: returns the same instance when there is nothing to add, so
     * sub-agent reference reuse is preserved when parent and child toolkits share the
     * same bindings. Only a whitelist union is performed; groups bound to ungranted
     * skills are ignored.
     *
     * @param surface the resolved or inherited grant set
     * @param toolkit the agent's toolkit holding the skill bindings
     * @return the enriched surface, or the same instance when nothing was added
     */
    private static CapabilitySurface expandSkillBoundGroups(
            CapabilitySurface surface, Toolkit toolkit) {
        Set<String> grantedSkills = surface.allowedSkills();
        if (grantedSkills == null || grantedSkills.isEmpty()) {
            return surface;
        }
        Set<String> boundGroups = new HashSet<>();
        for (String entry : grantedSkills) {
            // Entries are names (the recommended form); a full-skillId entry (name_source)
            // resolves to its name part — bindings are name-keyed.
            boundGroups.addAll(
                    toolkit.findSkillToolGroupsByActivateOnSkill(SkillUtil.parseSkillName(entry)));
        }
        if (boundGroups.isEmpty()) {
            return surface;
        }
        Set<String> existing = surface.allowedToolGroups();
        if (existing != null && existing.containsAll(boundGroups)) {
            return surface;
        }
        Set<String> merged = new HashSet<>(existing != null ? existing : Set.of());
        merged.addAll(boundGroups);
        return new CapabilitySurface(surface.allowedSkills(), merged, surface.allowedTools());
    }

    /**
     * Invokes {@link MiddlewareBase#onAgentStateReady} for every {@code ON_AGENT_STATE_READY}
     * participant ({@link #middlewaresAt}) in list order (= {@code order()} descending). No
     * isolation: an exception propagates to the caller unchanged and the remaining middlewares
     * are not invoked. {@code msgs} is the per-subscription private mutable copy, so in-place
     * adjustments apply to the rest of the call only.
     */
    private void onAgentStateReady(RuntimeContext ctx, AgentState state, List<Msg> msgs) {
        for (MiddlewareBase mw :
                middlewaresAt(MiddlewareBase.ExtensionPoint.ON_AGENT_STATE_READY)) {
            mw.onAgentStateReady(this, ctx, state, msgs);
        }
    }

    @Override
    protected Mono<Msg> seedSystemMsg(Object callScope) {
        CallExecution scope = callScope instanceof CallExecution ce ? ce : null;
        String base = sysPrompt != null ? sysPrompt.trim() : "";
        return applySystemPromptMiddlewares(base, scope)
                .filter(prompt -> !prompt.isEmpty())
                .map(
                        prompt ->
                                SystemMessage.builder()
                                        .name("system")
                                        .content(TextBlock.builder().text(prompt).build())
                                        .build());
    }

    @Override
    protected List<Msg> inputsForCall(Object scope, List<Msg> inputs) {
        if (!(scope instanceof CallExecution ce)
                || InvocationRecorder.from(ce.rc) == null
                || inputs == null) return inputs;
        Set<String> accepted = InvocationRecorder.from(ce.rc).acceptedMessageIds();
        return inputs.stream().filter(message -> !accepted.contains(message.getId())).toList();
    }

    @Override
    protected Mono<Void> beforeCallComplete(Object scope, Msg result) {
        if (!(scope instanceof CallExecution execution)) return Mono.empty();
        RunOutcome.Status status = RunOutcome.fromResult(result).status();
        Mono<Void> completion = Mono.empty();
        // A turn that ends in anything but a suspension leaves no retry pending. doCall saved
        // ahead of this point, so save again: without it a state store would revive the
        // transcript on the next call.
        if (execution.state.getFinalAnswerRetry() != null
                && status != RunOutcome.Status.SUSPENDED) {
            execution.state.setFinalAnswerRetry(null);
            completion = saveStateToSession(execution);
        }
        InvocationRecorder recorder = InvocationRecorder.from(execution.rc);
        if (recorder != null && status == RunOutcome.Status.COMPLETED) recorder.finalizationStep();
        for (var middleware : middlewaresAt(MiddlewareBase.ExtensionPoint.ON_AGENT_FINISH)) {
            completion =
                    completion.then(
                            Mono.defer(() -> middleware.onAgentFinish(this, execution.rc, result)));
        }
        return completion;
    }

    private static Mono<Void> hostBoundary(
            RuntimeContext context, AgentState state, AgentExecutionHost.Boundary boundary) {
        return Mono.defer(
                () -> {
                    var host = context == null ? null : context.get(AgentExecutionHost.class);
                    return host == null
                            ? Mono.empty()
                            : host.beforeBoundary(boundary, context, state);
                });
    }

    @Override
    protected void onCallResult(Object scope, Msg result) {
        if (scope instanceof CallExecution ce) {
            InvocationRecorder recorder = InvocationRecorder.from(ce.rc);
            if (recorder != null) recorder.result(result);
        }
    }

    @Override
    protected RuntimeContext runtimeForCall(Object scope) {
        return scope instanceof CallExecution ce ? ce.rc : null;
    }

    @Override
    protected AgentState stateForCall(Object callScope) {
        return callScope instanceof CallExecution ce ? ce.state : getAgentState();
    }

    /**
     * Returns the middlewares active at the given extension point, in onion-chain order.
     *
     * <p>The list is an immutable construction-time snapshot and is empty when no middleware
     * participates at this point.
     *
     * @param point the extension point
     * @return immutable participant list, never {@code null}
     */
    public List<MiddlewareBase> middlewaresAt(MiddlewareBase.ExtensionPoint point) {
        return groupedMiddlewares.getOrDefault(point, List.of());
    }

    private Mono<String> applySystemPromptMiddlewares(String prompt, CallExecution scope) {
        List<MiddlewareBase> participants =
                middlewaresAt(MiddlewareBase.ExtensionPoint.ON_SYSTEM_PROMPT);
        if (participants.isEmpty()) {
            return Mono.just(prompt);
        }
        RuntimeContext ctx = scope != null ? scope.rc : null;
        Mono<String> result = Mono.just(prompt);
        for (MiddlewareBase mw : participants) {
            result = result.flatMap(p -> mw.onSystemPrompt(this, ctx, p));
        }
        // 提示词与模型、执行器共用调用入口的工具配置，避免前序中间件改写 RuntimeContext 后产生分歧。
        return scope == null
                ? result
                : result.contextWrite(c -> c.put(ToolRequestConfig.class, scope.toolRequestConfig));
    }

    @Override
    protected void consumeSystemMsgAfterPreCall(Msg systemMsg, Object callScope) {
        CallExecution ce = (CallExecution) callScope;
        ce.systemMsg = systemMsg;
    }

    private RuntimeContext buildMergedRuntimeContext(RuntimeContext run) {
        if (actionObserver != null) {
            RuntimeContext base = run != null ? run : RuntimeContext.empty();
            String sid = base.getSessionId();
            run =
                    RuntimeContext.builder(base)
                            .sessionId(sid == null || sid.isBlank() ? defaultSessionId : sid)
                            .put(ActionObserver.CONTEXT_KEY, actionObserver)
                            .build();
        }
        if (run == null) {
            if (toolExecutionContext != null) {
                return RuntimeContext.builder().toolExecutionContext(toolExecutionContext).build();
            }
            return RuntimeContext.empty();
        }
        if (toolExecutionContext != null) {
            return RuntimeContext.builder(run)
                    .toolExecutionContext(
                            ToolExecutionContext.merge(
                                    run.asToolExecutionContext(), toolExecutionContext))
                    .build();
        }
        return run;
    }

    /**
     * Calls the agent with a per-call {@link RuntimeContext} (metadata for hooks and tools, not
     * persisted).
     */
    public Mono<Msg> call(List<Msg> msgs, RuntimeContext context) {
        return callInternal(msgs, context, this::doCall);
    }

    public Mono<Msg> call(List<Msg> msgs, Class<?> structuredOutputClass, RuntimeContext context) {
        return callInternal(msgs, context, m -> doCall(m, structuredOutputClass));
    }

    public Mono<Msg> call(List<Msg> msgs, JsonNode outputSchema, RuntimeContext context) {
        return callInternal(msgs, context, m -> doCall(m, outputSchema));
    }

    /**
     * Calls the agent with a plain text input and per-call {@link RuntimeContext}.
     *
     * @param text    input text (wrapped into a {@link UserMessage})
     * @param context per-call runtime context
     * @return response message
     */
    public Mono<Msg> call(String text, RuntimeContext context) {
        return call(List.of(new UserMessage(text)), context);
    }

    /**
     * Calls the agent with a plain text input, structured output class, and per-call
     * {@link RuntimeContext}.
     *
     * @param text                 input text (wrapped into a {@link UserMessage})
     * @param structuredOutputClass class defining the structure
     * @param context              per-call runtime context
     * @return response message with structured data in metadata
     */
    public Mono<Msg> call(String text, Class<?> structuredOutputClass, RuntimeContext context) {
        return call(List.of(new UserMessage(text)), structuredOutputClass, context);
    }

    /**
     * Calls the agent with a plain text input, structured output JSON schema, and per-call
     * {@link RuntimeContext}.
     *
     * @param text         input text (wrapped into a {@link UserMessage})
     * @param outputSchema JSON schema defining the structure
     * @param context      per-call runtime context
     * @return response message with structured data in metadata
     */
    public Mono<Msg> call(String text, JsonNode outputSchema, RuntimeContext context) {
        return call(List.of(new UserMessage(text)), outputSchema, context);
    }

    /**
     * Attaches the caller-supplied {@link RuntimeContext} to the Reactor Context of the given
     * publisher under {@link AgentBase#RUNTIME_CONTEXT_KEY}, so the call lifecycle reads it
     * per-subscription (concurrency-safe) rather than from a shared instance field.
     */
    private Mono<Msg> withRuntimeContext(Mono<Msg> mono, RuntimeContext context) {
        return context == null ? mono : mono.contextWrite(c -> c.put(RUNTIME_CONTEXT_KEY, context));
    }

    private Flux<Event> withRuntimeContext(Flux<Event> flux, RuntimeContext context) {
        return context == null ? flux : flux.contextWrite(c -> c.put(RUNTIME_CONTEXT_KEY, context));
    }

    // ==================== Interrupt (per-session) ====================

    /**
     * @deprecated Use {@link #interrupt(String, String)} with explicit userId/sessionId.
     */
    @Deprecated
    @Override
    public void interrupt() {
        interrupt(null, defaultSessionId);
    }

    /** @deprecated Use {@link #interrupt(String, String, Msg)} with explicit userId/sessionId. */
    @Deprecated
    @Override
    public void interrupt(Msg msg) {
        interrupt(null, defaultSessionId, msg);
    }

    /** @deprecated Use {@link #interrupt(String, String)} with explicit userId/sessionId. */
    @Deprecated
    @Override
    public void interrupt(InterruptSource source) {
        interruptRunning(slotKey(null, defaultSessionId), source, null);
    }

    /**
     * Interrupts the in-flight call identified by the given {@link RuntimeContext}.
     * Uses {@code ctx.getUserId()} and {@code ctx.getSessionId()} to locate the session.
     *
     * @param ctx the runtime context identifying the session to interrupt
     */
    public void interrupt(RuntimeContext ctx) {
        interrupt(ctx, null);
    }

    /**
     * Interrupts the in-flight call identified by the given {@link RuntimeContext} with an
     * associated user message.
     *
     * @param ctx the runtime context identifying the session to interrupt
     * @param msg optional user message to attach to the interrupt signal
     */
    public void interrupt(RuntimeContext ctx, Msg msg) {
        interruptRunning(slotKey(ctx), InterruptSource.USER, msg);
    }

    /**
     * Abandon a suspended confirmation or external execution without running the tool or
     * calling the model. Validate the request against the loaded session under the same
     * execution gate as a normal reply, and keep the rest of the conversation intact.
     */
    public Mono<Void> abandonToolRequest(String replyId, RuntimeContext context) {
        Objects.requireNonNull(context, "context");
        if (replyId == null || replyId.isBlank()) {
            throw new IllegalArgumentException("A pending request reply ID is required");
        }
        return Mono.defer(
                () -> {
                    var saved = new AtomicBoolean();
                    Mono<Msg> abandon =
                            Mono.deferContextual(
                                    view -> {
                                        CallExecution scope = scopeFrom(view);
                                        scope.abandonToolRequest(replyId);
                                        // A failed save leaves the original request resumable.
                                        // Cancellation cleanup owns any in-flight write.
                                        scope.replyAccepted =
                                                view.getOrDefault(
                                                        ToolResume.ACCEPTED_KEY, partial -> {});
                                        scope.replyValidated =
                                                view.getOrDefault(ToolResume.VALIDATED_KEY, null);
                                        scope.markReplyApplied();
                                        return saveStateToSession(scope)
                                                .doOnSuccess(unused -> saved.set(true))
                                                .then(Mono.empty());
                                    });
                    // Middleware may finish a call before it reaches the session.
                    return callInternal(List.of(), context, ignored -> abandon)
                            .doOnSuccess(
                                    ignored -> {
                                        if (!saved.get()) {
                                            throw new IllegalStateException(
                                                    "Tool request was not abandoned");
                                        }
                                    })
                            .then();
                });
    }

    /**
     * Interrupts the in-flight call for a specific {@code (userId, sessionId)} session.
     *
     * @param userId the user id ({@code null} = anonymous / single-tenant)
     * @param sessionId the session id
     */
    public void interrupt(String userId, String sessionId) {
        interrupt(userId, sessionId, null);
    }

    /**
     * Interrupts the in-flight call for a specific {@code (userId, sessionId)} session with an
     * associated user message.
     */
    public void interrupt(String userId, String sessionId, Msg msg) {
        interruptRunning(slotKey(userId, sessionId), InterruptSource.USER, msg);
    }

    /**
     * @deprecated since 2.0.0, for removal. Use {@link #streamEvents(List)} (and overloads that
     *     accept {@link RuntimeContext} via {@code call()}-driven lifecycle) for the
     *     fine-grained {@code AgentEvent} stream.
     */
    @Deprecated(since = "2.0.0", forRemoval = true)
    public Flux<Event> stream(List<Msg> msgs, StreamOptions options, RuntimeContext context) {
        return withRuntimeContext(stream(msgs, options), context);
    }

    /**
     * @deprecated since 2.0.0, for removal. Use {@link #streamEvents(List)} for the
     *     fine-grained {@code AgentEvent} stream.
     */
    @Deprecated(since = "2.0.0", forRemoval = true)
    public Flux<Event> stream(
            List<Msg> msgs,
            StreamOptions options,
            Class<?> structuredModel,
            RuntimeContext context) {
        return withRuntimeContext(stream(msgs, options, structuredModel), context);
    }

    /**
     * @deprecated since 2.0.0, for removal. Use {@link #streamEvents(List)} for the
     *     fine-grained {@code AgentEvent} stream.
     */
    @Deprecated(since = "2.0.0", forRemoval = true)
    public Flux<Event> stream(
            List<Msg> msgs, StreamOptions options, JsonNode schema, RuntimeContext context) {
        return withRuntimeContext(stream(msgs, options, schema), context);
    }

    // ==================== Shared agent-stream core ====================

    /**
     * Overrides the base-class hook so that every {@code call()} variant — including structured
     * output and context-bearing overloads — runs through the same {@link #buildAgentStream} core
     * as {@code streamEvents()}.  This guarantees that the {@code onAgent} middleware chain fires
     * on <em>all</em> invocation paths, not only on the streaming path.
     *
     * <p>The result is extracted from the {@link AgentResultEvent} emitted by
     * {@link #buildAgentStream} before {@link AgentEndEvent}.
     */
    @Override
    protected Mono<Msg> callInternal(
            List<Msg> msgs, RuntimeContext context, Function<List<Msg>, Mono<Msg>> doCallFn) {
        return buildAgentStream(msgs, context, doCallFn)
                .filter(e -> e instanceof AgentResultEvent)
                .cast(AgentResultEvent.class)
                .map(AgentResultEvent::getResult)
                .takeLast(1)
                .next();
    }

    /**
     * Single implementation shared by both {@code call()} (via {@link #callInternal}) and
     * {@code streamEvents()}.
     *
     * <p>The stream is bookended by {@link AgentStartEvent} / {@link AgentEndEvent}, wraps the
     * full {@link AgentBase#runLifecycle} (shutdown guard, serialization gate, pre/post hooks,
     * tracing), and emits {@link AgentResultEvent} carrying the final {@link Msg} immediately
     * before {@link AgentEndEvent}.  The {@code onAgent} middleware chain is applied exactly
     * once around this core.
     *
     * @param msgs      input messages
     * @param context   caller-supplied per-call {@link RuntimeContext}, or {@code null}
     * @param doCallFn  the concrete call implementation ({@link #doCall} or a structured-output
     *                  variant) passed straight through to {@link AgentBase#runLifecycle}
     * @return event stream covering the full agent invocation lifecycle
     */
    private Flux<AgentEvent> buildAgentStream(
            List<Msg> msgs, RuntimeContext context, Function<List<Msg>, Mono<Msg>> doCallFn) {
        return Flux.deferContextual(
                view -> {
                    RunControl inherited = RunControl.current(view, getAgentId());
                    RuntimeContext source =
                            context != null
                                    ? context
                                    : view.getOrDefault(
                                            RUNTIME_CONTEXT_KEY, RuntimeContext.empty());
                    RunControl control =
                            inherited != null
                                    ? inherited
                                    : new RunControl(
                                            getAgentId(),
                                            source == null ? null : source.getRunId());
                    RuntimeContext effective =
                            RuntimeContext.builder(source).runId(control.runId()).build();
                    ThreadKey key = threadKey(effective);
                    String turnId = effective.getTurnId();
                    ExecutionIdentity identity =
                            new ExecutionIdentity(
                                    key.agentId(),
                                    key.sessionId(),
                                    effective.getThreadId(),
                                    turnId,
                                    control.runId());
                    effective.put(ExecutionIdentity.CONTEXT_KEY, identity);
                    if (isIncompleteTaskContinuationEnabled()) {
                        effective.put(ContinuationSuppression.class, new ContinuationSuppression());
                    } else if (effective.get(ContinuationSuppression.class) != null) {
                        effective.put(ContinuationSuppression.class, null);
                    }
                    // Only this call may consume the reply or publish a prompt to its step.
                    // Middleware and hooks can invoke other agents before entering doCallFn.
                    var resume = ToolResume.capture(view);
                    Function<List<Msg>, Mono<Msg>> target =
                            resume.isEmpty()
                                    ? doCallFn
                                    : input -> doCallFn.apply(input).contextWrite(resume);
                    Flux<AgentEvent> events =
                            resolveModelAtEntry(
                                    effective,
                                    buildIdentifiedAgentStream(msgs, effective, target, control)
                                            .doOnNext(
                                                    event -> {
                                                        if (event.getSource() == null
                                                                || event.getSource().isBlank())
                                                            event.withExecution(identity);
                                                    })
                                            .doOnEach(
                                                    signal -> {
                                                        if (signal.isOnComplete()
                                                                || signal.isOnError())
                                                            source.setAgentState(
                                                                    effective.getAgentState());
                                                    }));
                    if (!resume.isEmpty()) events = events.contextWrite(ToolResume::clear);
                    if (inherited != null) return events.contextWrite(RunControl::detach);
                    return events.doOnComplete(() -> control.finish(AgentRun.Status.COMPLETED))
                            .doOnError(error -> control.finish(AgentRun.Status.FAILED))
                            .doOnCancel(control::cancel);
                });
    }

    /**
     * Resolves the agent's identity string once at run entry, off the subscriber's thread: {@code
     * ModelRegistry.resolve} may run a factory or wait on a shared in-flight creation, which
     * must never block a Reactor event-loop thread. The resolved instance is memoized into
     * {@code effective} by {@link #getModel(RuntimeContext)}, so every later model boundary of
     * the run is a plain cache read. Runs with a pinned model, and agents configured with a
     * {@link Model} instance, skip the scheduler hop — there is nothing to resolve.
     */
    private Flux<AgentEvent> resolveModelAtEntry(
            RuntimeContext effective, Flux<AgentEvent> events) {
        if (modelIdentity == null || effective.get(Model.class) != null) {
            return events;
        }
        return Mono.fromCallable(() -> getModel(effective))
                .subscribeOn(ModelSchedulers.requests())
                .thenMany(events);
    }

    private Flux<AgentEvent> buildIdentifiedAgentStream(
            List<Msg> msgs,
            RuntimeContext context,
            Function<List<Msg>, Mono<Msg>> doCallFn,
            RunControl control) {
        String replyId = UUID.randomUUID().toString().replace("-", "");
        Function<AgentInput, Flux<AgentEvent>> core =
                input ->
                        Flux.<AgentEvent>create(
                                sink -> {
                                    sink.next(
                                            new AgentStartEvent(
                                                    threadKey(context).sessionId(),
                                                    replyId,
                                                    getName()));
                                    reactor.util.context.Context subscriberCtx =
                                            reactor.util.context.Context.of(sink.contextView());

                                    // Call runLifecycle directly — NOT call() — to avoid the
                                    // onAgent chain being applied a second time.
                                    Mono<Msg> lifecycle =
                                            runLifecycle(input.msgs(), doCallFn)
                                                    .contextWrite(control::attach);
                                    if (context != null) {
                                        lifecycle =
                                                lifecycle.contextWrite(
                                                        c -> c.put(RUNTIME_CONTEXT_KEY, context));
                                    }
                                    // Do not install AgentEventEmitter.CONTEXT_KEY when the
                                    // deprecated stream() → SubagentEventBus path is driving
                                    // this invocation. On that path AgentSpawnTool reads
                                    // SubagentEventBus.CONTEXT_KEY to forward child events;
                                    // installing CONTEXT_KEY here would cause execLocalSync to
                                    // take the AgentEvent path instead of the bus path, routing
                                    // child events into this Flux's internal sink where they get
                                    // filtered out by callInternal before reaching the caller.
                                    boolean isSubagentBusPath =
                                            subscriberCtx.hasKey(SubagentEventBus.CONTEXT_KEY);
                                    Disposable lifecycleDisposable =
                                            lifecycle
                                                    .contextWrite(c -> c.put(EVENT_SINK_KEY, sink))
                                                    .contextWrite(
                                                            c ->
                                                                    isSubagentBusPath
                                                                            ? c
                                                                            : c.put(
                                                                                    AgentEventEmitter
                                                                                            .CONTEXT_KEY,
                                                                                    (AgentEventEmitter)
                                                                                            sink
                                                                                                    ::next))
                                                    .doFinally(
                                                            signal -> {
                                                                sink.next(
                                                                        new AgentEndEvent(replyId));
                                                                sink.complete();
                                                            })
                                                    .contextWrite(subscriberCtx)
                                                    .subscribe(
                                                            finalMsg ->
                                                                    sink.next(
                                                                            new AgentResultEvent(
                                                                                    finalMsg)),
                                                            sink::error);
                                    sink.onCancel(lifecycleDisposable);
                                },
                                FluxSink.OverflowStrategy.BUFFER);
        return MiddlewareChain.build(
                        middlewaresAt(MiddlewareBase.ExtensionPoint.ON_AGENT),
                        this,
                        context,
                        MiddlewareBase::onAgent,
                        core)
                .apply(new AgentInput(msgs == null ? List.of() : msgs));
    }

    /**
     * Prepare a single-use event execution handle without starting the call. Adopts the context's
     * runId when supplied; otherwise allocates an identity for the handle. A null context is equivalent to {@link
     * RuntimeContext#empty()} for the whole call chain — the reactive context always carries a
     * (possibly empty) context.
     */
    public AgentRun<AgentEvent> prepareRun(List<Msg> msgs, RuntimeContext context) {
        RuntimeContext effective = context != null ? context : RuntimeContext.empty();
        return AgentRun.create(
                getAgentId(), effective.getRunId(), () -> streamEvents(msgs, effective));
    }

    /**
     * Prepare a single-use reply execution handle without starting the call. Adopts the context's
     * runId when supplied; otherwise allocates an identity for the handle. A null context is equivalent to {@link
     * RuntimeContext#empty()} for the whole call chain — the reactive context always carries a
     * (possibly empty) context.
     */
    public AgentRun<Msg> prepareCall(List<Msg> msgs, RuntimeContext context) {
        RuntimeContext effective = context != null ? context : RuntimeContext.empty();
        return AgentRun.create(getAgentId(), effective.getRunId(), () -> call(msgs, effective));
    }

    // ==================== streamEvents public API ====================

    /**
     * Stream fine-grained {@link AgentEvent}s from the full agent lifecycle.
     *
     * <p>Both {@code call()} and {@code streamEvents()} share the same internal
     * {@link #buildAgentStream} core, so the {@code onAgent} middleware chain fires on all paths.
     * The stream includes {@link AgentResultEvent} (carrying the final {@link Msg}) immediately
     * before {@link AgentEndEvent}.
     *
     * @param msgs input messages
     * @return event stream covering the full agent invocation lifecycle
     */
    public Flux<AgentEvent> streamEvents(List<Msg> msgs) {
        return streamEvents(msgs, (RuntimeContext) null);
    }

    /**
     * Stream fine-grained {@link AgentEvent}s for a single input message.
     *
     * @param msg input message
     * @return event stream covering the full agent invocation lifecycle
     */
    public Flux<AgentEvent> streamEvents(Msg msg) {
        return streamEvents(List.of(msg));
    }

    /**
     * Stream fine-grained {@link AgentEvent}s with a caller-supplied {@link RuntimeContext}.
     *
     * <p>Delegates directly to {@link #buildAgentStream} — the same core used by {@code call()}.
     * Concurrent invocations do not share any state; each subscription gets its own event sink and
     * lifecycle execution.
     *
     * @param msgs input messages
     * @param context runtime context to propagate into the call
     * @return event stream covering the full agent invocation lifecycle
     */
    public Flux<AgentEvent> streamEvents(List<Msg> msgs, RuntimeContext context) {
        return buildAgentStream(msgs, context, this::doCall);
    }

    /**
     * Stream fine-grained {@link AgentEvent}s with structured output driven by a target class.
     *
     * <p>Semantically equivalent to {@code call(List, Class, RuntimeContext)}: the model's native
     * {@code response_format} path is preferred when supported, otherwise the synthetic
     * {@code generate_response} tool is used as a fallback. The final {@link AgentResultEvent}
     * carries a {@link Msg} whose {@code hasStructuredData()} is {@code true}.
     *
     * <p>A bare {@code null} for {@code structuredOutputClass} is ambiguous between this overload
     * and its {@code JsonNode} sibling — use an explicit cast (e.g. {@code (Class<?>) null}) or the
     * plain {@link #streamEvents(List, RuntimeContext)} overload instead.
     *
     * @param msgs input messages
     * @param structuredOutputClass class defining the expected structure
     * @param context runtime context to propagate into the call
     * @return event stream covering the full agent invocation lifecycle
     */
    public Flux<AgentEvent> streamEvents(
            List<Msg> msgs, Class<?> structuredOutputClass, RuntimeContext context) {
        return buildAgentStream(msgs, context, m -> doCall(m, structuredOutputClass));
    }

    /**
     * Stream fine-grained {@link AgentEvent}s with structured output driven by a JSON schema.
     *
     * <p>Semantically equivalent to {@code call(List, JsonNode, RuntimeContext)}: the model's
     * native {@code response_format} path is preferred when supported, otherwise the synthetic
     * {@code generate_response} tool is used as a fallback.
     *
     * <p>A bare {@code null} for {@code outputSchema} is ambiguous between this overload and its
     * {@code Class} sibling — use an explicit cast (e.g. {@code (JsonNode) null}) or the plain
     * {@link #streamEvents(List, RuntimeContext)} overload instead.
     *
     * @param msgs input messages
     * @param outputSchema JSON schema defining the expected structure
     * @param context runtime context to propagate into the call
     * @return event stream covering the full agent invocation lifecycle
     */
    public Flux<AgentEvent> streamEvents(
            List<Msg> msgs, JsonNode outputSchema, RuntimeContext context) {
        return buildAgentStream(msgs, context, m -> doCall(m, outputSchema));
    }

    /**
     * Stream fine-grained {@link AgentEvent}s for a single input message with a caller-supplied
     * {@link RuntimeContext}.
     *
     * @param msg input message
     * @param context runtime context to propagate into the call
     * @return event stream covering the full agent invocation lifecycle
     */
    public Flux<AgentEvent> streamEvents(Msg msg, RuntimeContext context) {
        return streamEvents(List.of(msg), context);
    }

    /**
     * Stream fine-grained {@link AgentEvent}s for a single input message with structured output
     * (class-driven) and a caller-supplied {@link RuntimeContext}.
     *
     * @param msg input message
     * @param structuredOutputClass class defining the expected structure
     * @param context runtime context to propagate into the call
     * @return event stream covering the full agent invocation lifecycle
     */
    public Flux<AgentEvent> streamEvents(
            Msg msg, Class<?> structuredOutputClass, RuntimeContext context) {
        return streamEvents(List.of(msg), structuredOutputClass, context);
    }

    /**
     * Stream fine-grained {@link AgentEvent}s for a single input message with structured output
     * (JSON-schema-driven) and a caller-supplied {@link RuntimeContext}.
     *
     * @param msg input message
     * @param outputSchema JSON schema defining the expected structure
     * @param context runtime context to propagate into the call
     * @return event stream covering the full agent invocation lifecycle
     */
    public Flux<AgentEvent> streamEvents(Msg msg, JsonNode outputSchema, RuntimeContext context) {
        return streamEvents(List.of(msg), outputSchema, context);
    }

    /**
     * Stream fine-grained {@link AgentEvent}s for a plain text input.
     *
     * @param text input text (wrapped into a {@link UserMessage})
     * @return event stream covering the full agent invocation lifecycle
     */
    public Flux<AgentEvent> streamEvents(String text) {
        return streamEvents(new UserMessage(text));
    }

    /**
     * Stream fine-grained {@link AgentEvent}s for a plain text input with a caller-supplied
     * {@link RuntimeContext}.
     *
     * @param text    input text (wrapped into a {@link UserMessage})
     * @param context runtime context to propagate into the call
     * @return event stream covering the full agent invocation lifecycle
     */
    public Flux<AgentEvent> streamEvents(String text, RuntimeContext context) {
        return streamEvents(new UserMessage(text), context);
    }

    /**
     * Stream fine-grained {@link AgentEvent}s for a plain text input with structured output
     * (class-driven) and a caller-supplied {@link RuntimeContext}.
     *
     * @param text input text (wrapped into a {@link UserMessage})
     * @param structuredOutputClass class defining the expected structure
     * @param context runtime context to propagate into the call
     * @return event stream covering the full agent invocation lifecycle
     */
    public Flux<AgentEvent> streamEvents(
            String text, Class<?> structuredOutputClass, RuntimeContext context) {
        return streamEvents(new UserMessage(text), structuredOutputClass, context);
    }

    /**
     * Stream fine-grained {@link AgentEvent}s for a plain text input with structured output
     * (JSON-schema-driven) and a caller-supplied {@link RuntimeContext}.
     *
     * @param text input text (wrapped into a {@link UserMessage})
     * @param outputSchema JSON schema defining the expected structure
     * @param context runtime context to propagate into the call
     * @return event stream covering the full agent invocation lifecycle
     */
    public Flux<AgentEvent> streamEvents(
            String text, JsonNode outputSchema, RuntimeContext context) {
        return streamEvents(new UserMessage(text), outputSchema, context);
    }

    // ==================== Protected API ====================

    /**
     * Resolves the per-call {@link CallExecution} from the Reactor Context (carried by the shared
     * {@code call()} lifecycle). Falls back to the instance {@link #exec} when absent (e.g. legacy
     * paths that do not flow through {@code call()}), so concurrent calls each operate on their own
     * scope.
     */
    private CallExecution scopeFrom(reactor.util.context.ContextView cv) {
        Object scope = cv.getOrDefault(CALL_SCOPE_KEY, null);
        if (!(scope instanceof CallExecution ce)) {
            throw new IllegalStateException(
                    "No CallExecution in Reactor Context — scopeFrom called outside call"
                            + " lifecycle");
        }
        return ce;
    }

    private void bindEventSink(CallExecution scope, reactor.util.context.ContextView cv) {
        // When a forwarding emitter is present, the parent's tool is routing child
        // events through a source-tagging wrapper. Skip the direct FluxSink so
        // publishEvent() uses the forwarding emitter instead.
        boolean hasForwardingEmitter = cv.hasKey(AgentEventEmitter.FORWARDING_CONTEXT_KEY);
        if (!hasForwardingEmitter) {
            Object sink = cv.getOrDefault(EVENT_SINK_KEY, null);
            if (sink instanceof FluxSink) {
                @SuppressWarnings("unchecked")
                FluxSink<AgentEvent> eventSink = (FluxSink<AgentEvent>) sink;
                scope.eventSink = eventSink;
            }
        }
        if (scope.eventSink == null) {
            AgentEventEmitter.fromForwardingContext(cv)
                    .ifPresent(ae -> scope.externalEventEmitter = ae);
        }
    }

    @Override
    protected Mono<Msg> doCall(List<Msg> msgs) {
        return Mono.deferContextual(
                cv -> {
                    CallExecution scope = scopeFrom(cv);
                    bindEventSink(scope, cv);
                    return scope.doCallInner(msgs)
                            .onErrorResume(error -> saveStateAfterCallFailure(scope, error))
                            .flatMap(result -> saveStateToSession(scope).thenReturn(result))
                            .switchIfEmpty(
                                    Mono.defer(
                                            () ->
                                                    saveStateToSession(scope)
                                                            .then(Mono.<Msg>empty())));
                });
    }

    // ==================== Structured output (per-call) ====================

    /** The tool request, if any, that a structured call may resume. */
    public enum ToolResume {
        NONE,
        CONFIRMATIONS,
        EXTERNAL_RESULTS;

        private static final Object REPLY_ID_KEY = new Object();
        private static final Object ACCEPTED_KEY = new Object();
        private static final Object VALIDATED_KEY = new Object();
        private static final Object INTERRUPTED_KEY = new Object();
        private static final Object PROMPT_KEY = new Object();
        private static final List<Object> KEYS =
                List.of(
                        ToolResume.class,
                        REPLY_ID_KEY,
                        ACCEPTED_KEY,
                        VALIDATED_KEY,
                        INTERRUPTED_KEY,
                        PROMPT_KEY);

        private static Context capture(ContextView view) {
            Context binding = Context.empty();
            if (view.hasKey(ToolResume.class) || view.hasKey(ACCEPTED_KEY)) {
                for (Object key : KEYS) {
                    if (view.hasKey(key)) binding = binding.put(key, view.get(key));
                }
            }
            return binding;
        }

        private static Context clear(Context ctx) {
            for (Object key : KEYS) ctx = ctx.delete(key);
            return ctx;
        }

        /**
         * Transfer a saved request to the current step before queuing the public event.
         * A cancelled step declines delivery so the session can close the request.
         * @hidden
         */
        public static Context onPrompt(Predicate<AgentEvent> receiver) {
            return Context.of(PROMPT_KEY, receiver);
        }

        /** Observe a committed reply even when a final-answer gate withholds its content. */
        public static Context onAccepted(Runnable callback) {
            return Context.of(ACCEPTED_KEY, (Consumer<Boolean>) partial -> callback.run());
        }

        /**
         * Bind an older SOP run to its verified session before its first reply write.
         * The request itself remains pending until the decision commits.
         * @hidden
         */
        public static Context onValidated(Runnable callback) {
            return Context.of(VALIDATED_KEY, callback);
        }

        /**
         * Report whether a committed reply left unanswered calls in the batch.
         * Check the enclosing step's interruption signal after agent middleware.
         * @hidden
         */
        public static Context onReply(Consumer<Boolean> accepted, BooleanSupplier interrupted) {
            return Context.of(ACCEPTED_KEY, accepted, INTERRUPTED_KEY, interrupted);
        }

        /** Bind a reply to the request that produced it, even if a tool call ID is reused. */
        public Context forRequest(String replyId) {
            return Context.of(ToolResume.class, this, REPLY_ID_KEY, replyId);
        }
    }

    @Override
    protected Mono<Msg> doCall(List<Msg> msgs, Class<?> structuredOutputClass) {
        return doStructuredCall(msgs, structuredOutputClass, null);
    }

    @Override
    protected Mono<Msg> doCall(List<Msg> msgs, JsonNode outputSchema) {
        return doStructuredCall(msgs, null, outputSchema);
    }

    /**
     * Structured-output call dispatcher. Routes to the native path (model's {@code response_format})
     * when the model supports it, otherwise falls back to the synthetic {@code generate_response}
     * tool approach.
     */
    private Mono<Msg> doStructuredCall(List<Msg> msgs, Class<?> targetClass, JsonNode schemaDesc) {
        if (targetClass == null && schemaDesc == null) {
            return Mono.error(
                    new IllegalArgumentException(
                            "Either targetClass or schemaDesc must be provided"));
        }
        if (targetClass != null && schemaDesc != null) {
            return Mono.error(
                    new IllegalArgumentException("Cannot provide both targetClass and schemaDesc"));
        }
        Map<String, Object> jsonSchema =
                targetClass != null
                        ? JsonSchemaUtils.generateSchemaFromClass(targetClass)
                        : JsonSchemaUtils.generateSchemaFromJsonNode(schemaDesc);
        return Mono.deferContextual(
                cv -> {
                    CallExecution scope = scopeFrom(cv);
                    ToolResume resume = cv.getOrDefault(ToolResume.class, null);
                    if (resume != null) {
                        BooleanSupplier interrupted =
                                cv.getOrDefault(ToolResume.INTERRUPTED_KEY, () -> false);
                        if (interrupted.getAsBoolean()) {
                            return Mono.error(new InterruptedException("SOP step interrupted"));
                        }
                        scope.bindToolResume(
                                resume, cv.getOrDefault(ToolResume.REPLY_ID_KEY, null));
                        scope.replyAccepted =
                                cv.getOrDefault(ToolResume.ACCEPTED_KEY, partial -> {});
                        scope.replyValidated = cv.getOrDefault(ToolResume.VALIDATED_KEY, null);
                        scope.promptReceiver = cv.getOrDefault(ToolResume.PROMPT_KEY, null);
                    }
                    bindEventSink(scope, cv);
                    List<String> activeGroups = scope.state.getToolContext().getActivatedGroups();
                    boolean hasTools =
                            !scope.activeToolkit
                                    .getToolSchemas(
                                            activeGroups,
                                            scope.toolRequestConfig,
                                            scope.rc.get(CapabilitySurface.class))
                                    .isEmpty();
                    // Probe the model actually serving this call (per-call modelId when set),
                    // not the build-time default: native structured-output support may differ.
                    Model callModel = getModel(scope.rc);
                    boolean useNative =
                            hasTools
                                    ? callModel.supportsNativeStructuredOutputWithTools()
                                    : callModel.supportsNativeStructuredOutput();
                    log.debug(
                            "Structured output routing: native={}, hasTools={} (agent={}#{})",
                            useNative,
                            hasTools,
                            getAgentId(),
                            getName());
                    Mono<Msg> response =
                            useNative
                                    ? doNativeStructuredCall(scope, msgs, jsonSchema)
                                    : doFallbackStructuredCall(
                                            scope, jsonSchema, () -> scope.doCallInner(msgs));
                    if (resume != null) {
                        // A nested agent call has its own session and input.
                        response = response.contextWrite(ToolResume::clear);
                    }
                    // Publish an external prompt only after the whole batch (including any
                    // local results) and its reply ID have been saved.
                    Mono<Void> save = Mono.defer(() -> saveStateToSession(scope));
                    // A persistence failure must never trigger another inference.
                    return response.flatMap(result -> save.thenReturn(result))
                            .switchIfEmpty(save.then(Mono.empty()));
                });
    }

    private Mono<Msg> doNativeStructuredCall(
            CallExecution scope, List<Msg> msgs, Map<String, Object> jsonSchema) {
        scope.nativeResponseFormat =
                ResponseFormat.jsonSchema(
                        JsonSchema.builder()
                                .name(STRUCTURED_OUTPUT_TOOL_NAME)
                                .schema(jsonSchema)
                                .build());

        return scope.doCallInner(msgs)
                .map(
                        result -> {
                            // Ordinary model answers are validated before the final-answer gate
                            // lands them. Only a summary or a direct tool result may also carry
                            // usable JSON. Neither may reopen an already closed turn.
                            GenerateReason reason = result.getGenerateReason();
                            if (reason == GenerateReason.TOOL_RETURN_DIRECT
                                    || reason == GenerateReason.MAX_ITERATIONS) {
                                try {
                                    return wrapStructuredResult(
                                                    result,
                                                    scope.nativeResponseFormat.getJsonSchema())
                                            .withGenerateReason(reason);
                                } catch (IllegalArgumentException ignored) {
                                    return result;
                                }
                            }
                            return result;
                        })
                .onErrorResume(
                        error -> {
                            scope.nativeResponseFormat = null;
                            // A fallback must never overturn a final-answer gate verdict.
                            if (error instanceof FinalAnswerGateEngine.GateError gateError) {
                                // A rejected answer can follow a completed tool. Keep the
                                // consumed confirmation and result when the caller retries.
                                Throwable cause = gateError.getCause();
                                return cause instanceof AgentExecutionHost.Paused
                                        ? Mono.error(cause)
                                        : saveStateAfterCallFailure(scope, cause);
                            }
                            if (error instanceof AgentExecutionHost.Paused
                                    || ExceptionUtils.containsInterruptedException(error)) {
                                return Mono.error(error);
                            }
                            if (error != scope.nativeFailure) {
                                return saveStateAfterCallFailure(scope, error);
                            }
                            log.warn(
                                    "Native structured output failed ({}) — falling back to"
                                            + " synthetic tool path",
                                    error.getMessage() != null
                                            ? error.getMessage()
                                            : error.getClass().getSimpleName());
                            // A rejected native answer has not landed in memory. Keep the
                            // input, accepted decisions and tool results, and retry only the
                            // reasoning phase. Re-entering doCallInner would replay the input.
                            return doFallbackStructuredCall(
                                    scope,
                                    jsonSchema,
                                    () -> scope.executeIteration(scope.lastSessionIteration));
                        });
    }

    /** Inject the synthetic generate_response tool before starting or resuming reasoning. */
    private Mono<Msg> doFallbackStructuredCall(
            CallExecution scope, Map<String, Object> jsonSchema, Supplier<Mono<Msg>> invocation) {
        scope.soTool = createStructuredOutputTool(jsonSchema);
        scope.finalAnswerGateEngine.structuredOutputTool(true);
        return invocation
                .get()
                .flatMap(
                        result -> {
                            // Only a successful generate_response acting stop bypassed the
                            // in-loop gate. Other outcomes must not be gated a second time.
                            if (scope.soCompleted
                                    && scope.soResultMsg != null
                                    && result.getGenerateReason()
                                            == GenerateReason.ACTING_STOP_REQUESTED) {
                                return certifyFallbackCompletion(scope, jsonSchema);
                            }
                            return Mono.just(result);
                        })
                .onErrorResume(error -> saveStateAfterCallFailure(scope, error));
    }

    /**
     * Certifies the fallback structured-output completion: extracts the payload of the completed
     * {@code generate_response} call, resets the completion markers so a vetoed round must call the
     * tool again, and consults the gate. The model's own payload is delivered as the tool produced
     * it — its input was already validated when the tool ran; re-validating the output would
     * reject what that validation allowed. Only a gate replacement is parsed and validated against
     * the schema, so a replacement breaking the contract fails closed.
     *
     * <p>A retry that re-completes {@code generate_response} surfaces here again and is certified
     * by the same rules. Bounded by the gate's retry fuse.
     */
    private Mono<Msg> certifyFallbackCompletion(
            CallExecution scope, Map<String, Object> jsonSchema) {
        ChatUsage aggregatedUsage = collectAggregatedUsage(scope.state);
        ThinkingBlock aggregatedThinking = collectLastThinking(scope.state);
        compressStructuredOutputContext(scope.state);
        Msg extracted = extractStructuredResult(scope.soResultMsg);
        Msg out = mergeCollectedMetadata(extracted, aggregatedUsage, aggregatedThinking);
        scope.soCompleted = false;
        scope.soResultMsg = null;
        JsonSchema exitSchema =
                JsonSchema.builder().name(STRUCTURED_OUTPUT_TOOL_NAME).schema(jsonSchema).build();
        return scope.finalAnswerGateEngine
                .gate(
                        out,
                        scope.lastSessionIteration,
                        FinishReason.FINAL_ANSWER,
                        accepted ->
                                accepted == out
                                        ? Mono.just(out)
                                        : Mono.fromCallable(
                                                () -> wrapStructuredResult(accepted, exitSchema)),
                        null)
                .flatMap(
                        gated -> {
                            if (scope.soCompleted
                                    && scope.soResultMsg != null
                                    && gated.getGenerateReason()
                                            == GenerateReason.ACTING_STOP_REQUESTED) {
                                return certifyFallbackCompletion(scope, jsonSchema);
                            }
                            return Mono.just(gated);
                        });
    }

    /**
     * Holds the structured-output contract: parses the message text as JSON, validates it
     * against the schema, and stamps the parsed payload as {@code STRUCTURED_OUTPUT} metadata.
     * Applied to a native response (the model's text or a gate replacement) and to a gate
     * replacement at the fallback completion exit; the fallback's own {@code
     * generate_response} payload is delivered as the tool produced it. A failure never
     * returns a message that breaks the caller's typed contract.
     *
     * @param result the accepted message whose text must be the structured payload
     * @param schema the exit's schema
     * @return the same message re-stamped with parsed {@code STRUCTURED_OUTPUT}
     *     metadata
     */
    private Msg wrapStructuredResult(Msg result, JsonSchema schema) {
        if (result == null) {
            return null;
        }
        String text = result.getTextContent();
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("Structured output is empty");
        }
        if (schema == null || schema.getSchema() == null) {
            throw new IllegalArgumentException("Structured output schema is required");
        }

        JsonNode payload;
        try {
            payload = JsonUtils.getJsonCodec().fromJson(text, JsonNode.class);
        } catch (Exception e) {
            throw new IllegalArgumentException(
                    "Structured output is not valid JSON: " + e.getMessage(), e);
        }

        if (validateStructuredOutput) {
            String validationError = ToolValidator.validateJsonOutput(payload, schema.getSchema());
            if (validationError != null) {
                throw new IllegalArgumentException(
                        "Structured output failed schema validation: " + validationError);
            }
        }

        Object parsed = JsonUtils.getJsonCodec().convertValue(payload, Object.class);
        Map<String, Object> metadata =
                new HashMap<>(result.getMetadata() != null ? result.getMetadata() : Map.of());
        metadata.put(MessageMetadataKeys.STRUCTURED_OUTPUT, parsed);
        return Msg.builderForRole(result.getRole())
                .id(result.getId())
                .name(result.getName())
                .content(result.getContent())
                .metadata(metadata)
                .timestamp(result.getTimestamp())
                .usage(result.getUsage())
                .build();
    }

    /**
     * Remove structured-output-related messages from the conversation context and append
     * the final response.
     *
     * <p>A model may emit a business tool call and the synthetic {@code generate_response} call in
     * the same assistant message. Dropping such a message wholesale would delete the business
     * {@link ToolUseBlock} while its {@link ToolResultBlock} stays in the context, breaking the
     * tool-use/result pairing that providers require. Mixed messages are therefore rebuilt with
     * only the internal structured-output blocks removed. Pure structured-output messages keep
     * the original whole-message removal.
     */
    private void compressStructuredOutputContext(AgentState agentState) {
        List<Msg> contextMutable = agentState.contextMutable();
        List<Msg> original = new ArrayList<>(contextMutable);
        contextMutable.clear();
        for (Msg msg : original) {
            if (!isStructuredOutputRelated(msg)) {
                contextMutable.add(msg);
                continue;
            }
            if (Boolean.TRUE.equals(
                    msg.getMetadata().get(MessageMetadataKeys.STRUCTURED_OUTPUT_REMINDER))) {
                continue;
            }
            List<ContentBlock> retained =
                    msg.getContent().stream()
                            .filter(
                                    block -> {
                                        if (block instanceof ToolUseBlock use) {
                                            return !STRUCTURED_OUTPUT_TOOL_NAME.equals(
                                                    use.getName());
                                        }
                                        if (block instanceof ToolResultBlock result) {
                                            return !STRUCTURED_OUTPUT_TOOL_NAME.equals(
                                                    result.getName());
                                        }
                                        return true;
                                    })
                            .toList();
            // Pure output messages keep the existing compression behavior. A mixed message
            // must retain its business calls, otherwise their results become orphaned.
            if (retained.stream().noneMatch(ToolUseBlock.class::isInstance)) {
                continue;
            }
            // This usage has already been collected for the final structured result.
            // Do not also charge it to the retained copy of the mixed message.
            Map<String, Object> metadata = new HashMap<>(msg.getMetadata());
            metadata.remove(MessageMetadataKeys.CHAT_USAGE);
            contextMutable.add(
                    Msg.builderForRole(msg.getRole())
                            .id(msg.getId())
                            .name(msg.getName())
                            .content(retained)
                            .metadata(metadata)
                            .timestamp(msg.getTimestamp())
                            .build());
        }
    }

    private boolean isStructuredOutputRelated(Msg msg) {
        Map<String, Object> metadata = msg.getMetadata();
        if (metadata != null
                && Boolean.TRUE.equals(
                        metadata.get(MessageMetadataKeys.STRUCTURED_OUTPUT_REMINDER))) {
            return true;
        }
        if (msg.getContentBlocks(ToolUseBlock.class).stream()
                .anyMatch(tu -> STRUCTURED_OUTPUT_TOOL_NAME.equals(tu.getName()))) {
            return true;
        }
        List<ToolResultBlock> results = msg.getContentBlocks(ToolResultBlock.class);
        return !results.isEmpty()
                && results.stream()
                        .allMatch(tr -> STRUCTURED_OUTPUT_TOOL_NAME.equals(tr.getName()));
    }

    private ChatUsage collectAggregatedUsage(AgentState agentState) {
        int totalInput = 0;
        int totalOutput = 0;
        int totalCached = 0;
        int totalCacheCreation = 0;
        int totalReasoning = 0;
        int totalToolUsePrompt = 0;
        double totalTime = 0;
        boolean hasUsage = false;
        for (Msg msg : agentState.getContext()) {
            if (isStructuredOutputRelated(msg) && msg.getRole() == MsgRole.ASSISTANT) {
                ChatUsage usage = msg.getChatUsage();
                if (usage != null) {
                    hasUsage = true;
                    totalInput += usage.getInputTokens();
                    totalOutput += usage.getOutputTokens();
                    totalCached += usage.getCachedTokens();
                    totalCacheCreation += usage.getCacheCreationTokens();
                    totalReasoning += usage.getReasoningTokens();
                    totalToolUsePrompt += usage.getToolUsePromptTokens();
                    totalTime += usage.getTime();
                }
            }
        }
        return hasUsage
                ? ChatUsage.builder()
                        .inputTokens(totalInput)
                        .outputTokens(totalOutput)
                        .cachedTokens(totalCached)
                        .cacheCreationTokens(totalCacheCreation)
                        .reasoningTokens(totalReasoning)
                        .toolUsePromptTokens(totalToolUsePrompt)
                        .time(totalTime)
                        .build()
                : null;
    }

    private ThinkingBlock collectLastThinking(AgentState agentState) {
        ThinkingBlock last = null;
        for (Msg msg : agentState.getContext()) {
            if (isStructuredOutputRelated(msg) && msg.getRole() == MsgRole.ASSISTANT) {
                ThinkingBlock tb = msg.getFirstContentBlock(ThinkingBlock.class);
                if (tb != null) {
                    last = tb;
                }
            }
        }
        return last;
    }

    /**
     * Build the per-call {@code generate_response} tool that captures the model's structured
     * response. The tool only stores the raw response payload; schema validation is performed by
     * the tool executor before this is invoked.
     */
    private AgentTool createStructuredOutputTool(Map<String, Object> schema) {
        return new AgentTool() {
            @Override
            public String getName() {
                return STRUCTURED_OUTPUT_TOOL_NAME;
            }

            @Override
            public String getDescription() {
                return "Generate the final structured response. Call this function when"
                        + " you have all the information needed to provide a complete answer.";
            }

            @Override
            public Map<String, Object> getParameters() {
                Map<String, Object> params = new HashMap<>();
                params.put("type", "object");

                // Shallow-copy the inner schema so we can safely hoist $defs to the outer params
                // root without mutating the shared `schema` instance.
                Map<String, Object> innerSchema = new HashMap<>(schema);
                Map<String, Object> hoistedDefs = new HashMap<>();
                hoistDefsKey(innerSchema, "$defs", hoistedDefs);
                hoistDefsKey(innerSchema, "definitions", hoistedDefs);

                params.put("properties", Map.of("response", innerSchema));
                params.put("required", List.of("response"));
                if (!hoistedDefs.isEmpty()) {
                    params.put("$defs", hoistedDefs);
                }
                return params;
            }

            @Override
            public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                return Mono.fromCallable(
                        () -> {
                            Object responseData = param.getInput().get("response");
                            String contentText = "";
                            if (responseData != null) {
                                try {
                                    contentText = JsonUtils.getJsonCodec().toJson(responseData);
                                } catch (Exception e) {
                                    contentText = responseData.toString();
                                }
                            }
                            Msg responseMsg =
                                    AssistantMessage.builder()
                                            .name(getName())
                                            .content(TextBlock.builder().text(contentText).build())
                                            .metadata(
                                                    responseData != null
                                                            ? Map.of("response", responseData)
                                                            : Map.of())
                                            .build();

                            Map<String, Object> toolMetadata = new HashMap<>();
                            toolMetadata.put("success", true);
                            toolMetadata.put("response_msg", responseMsg);

                            return ToolResultBlock.of(
                                    List.of(
                                            TextBlock.builder()
                                                    .text("Successfully generated response.")
                                                    .build()),
                                    toolMetadata);
                        });
            }
        };
    }

    /** Extract the structured result message from the {@code generate_response} tool result. */
    private Msg extractStructuredResult(Msg hookResultMsg) {
        if (hookResultMsg == null) {
            return null;
        }
        List<ToolResultBlock> toolResults = hookResultMsg.getContentBlocks(ToolResultBlock.class);
        for (ToolResultBlock result : toolResults) {
            if (result.getMetadata() != null
                    && Boolean.TRUE.equals(result.getMetadata().get("success"))
                    && result.getMetadata().containsKey("response_msg")) {
                Object responseMsgObj = result.getMetadata().get("response_msg");
                Msg responseMsg = toMsg(responseMsgObj);
                if (responseMsg != null) {
                    return extractResponseData(responseMsg);
                }
            }
        }
        return hookResultMsg;
    }

    /**
     * Restores a {@link Msg} from a metadata value.
     *
     * <p>After a JSON persistence round-trip (agent session save/load) the typed message
     * stored in {@code ToolResultBlock.metadata["response_msg"]} is restored as a {@code LinkedHashMap},
     * so it is converted back to its typed form here.
     *
     * @param value the raw metadata value
     * @return the typed message, or {@code null} if it cannot be restored
     */
    private static Msg toMsg(Object value) {
        if (value instanceof Msg msg) {
            return msg;
        }
        if (value instanceof Map<?, ?>) {
            try {
                return JsonUtils.getJsonCodec().convertValue(value, Msg.class);
            } catch (RuntimeException e) {
                log.warn("Failed to restore response_msg from tool result metadata", e);
                return null;
            }
        }
        return null;
    }

    private Msg extractResponseData(Msg responseMsg) {
        if (responseMsg.getMetadata() != null
                && responseMsg.getMetadata().containsKey("response")) {
            Object responseData = responseMsg.getMetadata().get("response");
            Map<String, Object> metadata = new HashMap<>(responseMsg.getMetadata());
            metadata.put(MessageMetadataKeys.STRUCTURED_OUTPUT, responseData);
            metadata.remove("response");
            return Msg.builderForRole(responseMsg.getRole())
                    .id(responseMsg.getId())
                    .name(responseMsg.getName())
                    .content(responseMsg.getContent())
                    .metadata(metadata)
                    .timestamp(responseMsg.getTimestamp())
                    .usage(responseMsg.getUsage())
                    .build();
        }
        return responseMsg;
    }

    /** Merge aggregated {@link ChatUsage} / {@link ThinkingBlock} into the final message. */
    private Msg mergeCollectedMetadata(Msg msg, ChatUsage chatUsage, ThinkingBlock thinking) {
        Map<String, Object> metadata =
                new HashMap<>(msg.getMetadata() != null ? msg.getMetadata() : Map.of());
        if (chatUsage != null) {
            metadata.put(MessageMetadataKeys.CHAT_USAGE, chatUsage);
        }

        List<ContentBlock> newContent;
        if (thinking != null) {
            newContent = new ArrayList<>();
            newContent.add(thinking);
            if (msg.getContent() != null) {
                newContent.addAll(msg.getContent());
            }
        } else {
            newContent = msg.getContent();
        }

        return Msg.builderForRole(msg.getRole())
                .id(msg.getId())
                .name(msg.getName())
                .content(newContent)
                .metadata(metadata)
                .timestamp(msg.getTimestamp())
                .usage(chatUsage)
                .build();
    }

    /** Hoist {@code $defs}/{@code definitions} from a nested schema up to the params root. */
    @SuppressWarnings("unchecked")
    private static void hoistDefsKey(
            Map<String, Object> innerSchema, String key, Map<String, Object> target) {
        Object raw = innerSchema.remove(key);
        if (raw instanceof Map<?, ?> defs && !defs.isEmpty()) {
            target.putAll((Map<String, Object>) defs);
        }
    }

    /**
     * Per-call execution scope: holds the active {@code (userId, sessionId)} slot's mutable
     * {@link AgentState} + {@link PermissionEngine} + slot key, and hosts the entire ReAct
     * reasoning loop. Non-static inner class so the loop references the enclosing agent's
     * immutable config ({@code model}, {@code toolkit}, {@code middlewares}, …) and lifecycle
     * helpers directly. Built per-call by {@link #activateSlotForContext(RuntimeContext)}.
     */
    final class CallExecution {
        private static final String PERMISSION_DENIED_BY_USER = "Permission denied by user";
        private static final String PERMISSION_DENIED_BY_RULES = "Permission denied by rules";
        private static final String OUTPUT_LIMIT_TOOL_ARGUMENTS =
                "Tool call not executed: the response stopped at its output token limit before"
                        + " complete arguments could be parsed. Do not repeat the same large"
                        + " arguments. Split the work into smaller tool calls or provide a"
                        + " shorter argument payload, then reissue the call.";
        private static final String INVALID_TOOL_ARGUMENTS =
                "Tool call not executed: its arguments were not a valid JSON object. Reissue"
                        + " the call with corrected JSON object arguments.";

        InterruptControl interruption = new InterruptControl();
        AgentState state;
        PermissionEngine permissionEngine;

        /**
         * The {@code (userId, sessionId)} identity this call was resolved to. Per-call loads and
         * saves use exactly this pair; it is never re-derived from {@link #slotKey}.
         */
        final String userId;

        /** Session half of the call identity; see {@link #userId}. */
        final String sessionId;

        /** Opaque cache / serialization key derived from {@link #userId} and {@link #sessionId}. */
        final String slotKey;

        /**
         * Store version observed when this call loaded {@link #state}. Used for CAS on save.
         * {@link AgentStateStore#UNVERSIONED} when the backend does not version.
         */
        long loadedVersion;

        /** Context size at load or last successful save; used by {@link ConflictPolicy#APPEND_MERGE}. */
        int loadedContextSize;

        /** Guards {@link #stateWriteInFlight} and {@link #stateWritesClosed}. */
        private final Object stateWriteLock = new Object();

        /** Last state write started by this call; already complete when none is running. */
        private CompletableFuture<Void> stateWriteInFlight =
                CompletableFuture.completedFuture(null);

        /** Set once the call is cancelled: no further state writes may start. */
        private boolean stateWritesClosed;

        /**
         * Registers a state write about to start.
         *
         * @return the future to complete when the write ends, or {@code null} when the call has
         *     been cancelled and must not write
         */
        CompletableFuture<Void> beginStateWrite() {
            synchronized (stateWriteLock) {
                if (stateWritesClosed) {
                    return null;
                }
                stateWriteInFlight = new CompletableFuture<>();
                return stateWriteInFlight;
            }
        }

        /** Stops new state writes and completes once the write already running (if any) ends. */
        Mono<Void> closeStateWrites() {
            CompletableFuture<Void> running;
            synchronized (stateWriteLock) {
                stateWritesClosed = true;
                running = stateWriteInFlight;
            }
            return Mono.fromFuture(running, true);
        }

        /**
         * Per-call system message, propagated across PreCallEvent → PreReasoningEvent /
         * PreSummaryEvent. Owned by a single logical execution: seeded to {@code null} at call
         * entry ({@code #beforeAgentExecution(List)}) and set by
         * {@link #consumeSystemMsgAfterPreCall(Msg, Object)}.
         */
        Msg systemMsg;

        /**
         * Per-call event sink for {@code streamEvents}. Bound in {@link ReActAgent#doCall(List)}
         * from the per-subscription Reactor Context ({@code EVENT_SINK_KEY}) and read by
         * {@link #publishEvent}.
         */
        FluxSink<AgentEvent> eventSink;

        ExecutionIdentity executionIdentity;

        /**
         * External event emitter for child-agent event forwarding. When a parent's tool (e.g.
         * {@code agent_spawn}) injects a forwarding emitter via
         * {@link AgentEventEmitter#FORWARDING_CONTEXT_KEY}, this child agent uses it to push
         * events into the parent's {@code streamEvents()} stream with source tagging. Takes
         * effect only when {@link #eventSink} is null.
         */
        AgentEventEmitter externalEventEmitter;

        /**
         * The call's {@link RuntimeContext} (caller-supplied metadata for hooks / tools). Set once
         * at call entry; read directly by the reasoning loop instead of the instance-level
         * {@code rc} so the loop is self-contained per call.
         */
        RuntimeContext rc;

        /**
         * Stable per-call reference to the agent's shared {@code toolkit}, resolved once in
         * {@code beforeAgentExecution}. The toolkit is never copied and never mutated per call;
         * per-call tool differences live on {@link #toolRequestConfig} and are composed with this
         * toolkit on demand, so concurrent calls on the same agent never observe each other's
         * differences. All toolkit access in this scope reads {@code activeToolkit} for uniformity.
         */
        Toolkit activeToolkit;

        /**
         * Per-call tool request config ({@link ToolRequestConfig#NONE} = use the shared toolkit
         * as-is). Carries the immutable per-call tool difference (external tools + merge mode);
         * the shared {@link #activeToolkit} is never copied or mutated.
         */
        ToolRequestConfig toolRequestConfig = ToolRequestConfig.NONE;

        /**
         * Per-call structured-output tool (the {@code generate_response} tool). Non-null only for
         * fallback structured-output calls (when the model does not support native structured
         * output). Lives on this scope rather than the shared toolkit so concurrent
         * structured-output calls do not collide.
         */
        AgentTool soTool;

        /** Set to {@code true} when the {@code generate_response} tool completes successfully. */
        boolean soCompleted;

        /** The tool result message from the successful {@code generate_response} call. */
        Msg soResultMsg;

        /**
         * Cumulative count of forced {@code generate_response} calls. {@code 0} = never forced;
         * when greater than {@code 0} the next reasoning round consumes the flag to force
         * {@code tool_choice} (or a prompt reminder), and the value doubles as the retry cap: at
         * {@code 3} we stop forcing and finish without structured data to avoid a deadlock loop.
         */
        int soForceToolChoiceCount;

        /**
         * Per-call referee of the {@code ON_FINAL_ANSWER} chain: consultation protocol,
         * per-call counters, guard, and projection. Owns the frozen chain (its working
         * data) and reaches every per-call service through the execution it holds.
         */
        final FinalAnswerGateEngine finalAnswerGateEngine =
                new FinalAnswerGateEngine(
                        middlewaresAt(MiddlewareBase.ExtensionPoint.ON_FINAL_ANSWER), this);

        /** Placeholder sentence written to the tool_result of a returnDirect tool. */
        private static final String RETURN_DIRECT_PLACEHOLDER =
                "Tool call completed. The result has been presented to the user as the final output"
                        + " of this turn.";

        /** Per-call incomplete-task continuation latch and counters. */
        ContinuationSuppression continuationSuppression;

        volatile boolean toolsAllowedInRound;
        volatile boolean actedInCall;
        volatile int incompleteTaskContinuations;
        volatile int consecutiveIncompleteTaskContinuations;

        /** Native structured-output format set on the per-call scope for native-path calls. */
        ResponseFormat nativeResponseFormat;

        /** Only a model request or its rejected native answer can trigger format fallback. */
        private Throwable nativeFailure;

        private Mono<Msg> validateNativeAnswer(Msg answer) {
            return Mono.fromCallable(
                            () ->
                                    wrapStructuredResult(
                                            answer, nativeResponseFormat.getJsonSchema()))
                    .doOnError(this::recordNativeFailure);
        }

        private void recordNativeFailure(Throwable error) {
            if (nativeResponseFormat != null) {
                nativeFailure = error;
            }
        }

        private ToolResume toolResume;
        private Consumer<Boolean> replyAccepted;
        private Runnable replyValidated;
        private final AtomicBoolean replyCommitted = new AtomicBoolean();
        private Predicate<AgentEvent> promptReceiver;
        private volatile String undeliveredPrompt;
        private Set<String> unanswered = Set.of();
        private AgentEvent pendingPrompt;
        private volatile boolean replyApplied;
        private volatile AtomicReference<List<Map.Entry<ToolUseBlock, ToolResultBlock>>>
                currentBatch;

        private void markReplyApplied() {
            if (replyValidated != null) replyValidated.run();
            replyApplied = true;
        }

        private void acknowledgeReply() {
            if (replyApplied && replyCommitted.compareAndSet(false, true)) {
                replyAccepted.accept(!unanswered.isEmpty());
            }
        }

        private void stateSaved() {
            acknowledgeReply();
            if (pendingPrompt != null) {
                // An interrupt may arrive while the request is being written. Keep
                // it undelivered so interrupt cleanup closes it in the same session.
                if (promptReceiver != null) throwIfInterrupted();
                publishPrompt(pendingPrompt);
            }
        }

        private void publishPrompt(AgentEvent event) {
            pendingPrompt = null;
            if (promptReceiver != null) {
                // Serialize the handoff with closeStateWrites. The event stream may
                // buffer this prompt until after the call has released its session.
                synchronized (stateWriteLock) {
                    if (stateWritesClosed || !promptReceiver.test(event)) return;
                    undeliveredPrompt = null;
                }
            }
            emitEvent(event);
        }

        private Mono<Void> commitReply(List<AgentEvent> events) {
            // Hold back public events and approved side effects until the save succeeds.
            return saveStateToSession(this)
                    .doOnSuccess(ignored -> events.forEach(this::emitEvent))
                    // A subscriber may interrupt synchronously at the reply event.
                    .then(checkInterrupted());
        }

        private void reconcileResumedTools() {
            // A subsequent suspension owns its own identity. Leave that request intact.
            if (!resolvePendingRequestReplyId(Msg.METADATA_CONFIRM_REQUEST_REPLY_ID).isEmpty())
                return;
            boolean suspended =
                    !resolvePendingRequestReplyId(Msg.METADATA_EXTERNAL_EXECUTION_REQUEST_REPLY_ID)
                            .isEmpty();
            if (!suspended && !unanswered.isEmpty()) {
                boolean confirming =
                        toolResume == ToolResume.CONFIRMATIONS
                                || (toolResume == null && !askingToolCalls(unanswered).isEmpty());
                interruptInteractions(unanswered, confirming);
                unanswered = Set.of();
            }
            var outstanding =
                    MessageUtils.extractPendingToolCalls(state.contextMutable(), getName());
            if (outstanding.isEmpty()) return;
            var completed = new HashMap<String, ToolResultBlock>();
            var batch = currentBatch;
            if (batch != null) {
                for (var pair : batch.get()) {
                    if (!pair.getValue().isSuspended()) {
                        completed.put(pair.getKey().getId(), pair.getValue());
                    }
                }
            }
            for (var call : outstanding) {
                var result = completed.get(call.getId());
                if (result == null) {
                    if (suspended) continue;
                    result =
                            ToolResultBlock.error(
                                            call.getId(),
                                            "Interrupted before a result was recorded.")
                                    .withState(ToolResultState.INTERRUPTED);
                } else {
                    result = result.withState(result.completedState());
                }
                Msg message =
                        isReturnDirectDeclaration(call)
                                ? buildReturnDirectPlaceholderMsg(call, result)
                                : ToolResultMessageBuilder.buildToolResultMsg(
                                        result, call, getName());
                state.contextMutable().add(message);
            }
        }

        CallExecution(
                AgentState state,
                PermissionEngine permissionEngine,
                String userId,
                String sessionId,
                long loadedVersion) {
            this.state = state;
            this.permissionEngine = permissionEngine;
            this.userId = userId;
            this.sessionId = sessionId;
            this.slotKey = slotKey(userId, sessionId);
            this.loadedVersion = loadedVersion;
            this.loadedContextSize = state != null ? state.getContext().size() : 0;
        }

        /**
         * Reads this execution's own signal; queued calls never share cancellation state.
         * Package-private: the gate engine re-checks it at the verdict boundary, so an
         * interrupt issued during a slow consultation is honored before anything ships.
         */
        Mono<Void> checkInterrupted() {
            return Mono.defer(
                    () ->
                            interruption.isInterrupted()
                                    ? Mono.error(
                                            new InterruptedException("Agent execution interrupted"))
                                    : Mono.empty());
        }

        // Synchronous callbacks cannot return an error publisher. Propagate the same
        // signal through Reactor to the agent's normal interruption handler.
        private void throwIfInterrupted() {
            if (interruption.isInterrupted()) {
                throw Exceptions.propagate(new InterruptedException("Agent execution interrupted"));
            }
        }

        /**
         * Passes every streamed element through until this execution is interrupted.
         *
         * <p>{@link #checkInterrupted()} is only a read of the interruption flag wrapped in a
         * {@code Mono}, so testing it per chunk through {@code concatMap} made every streamed chunk
         * cross an asynchronous boundary to reach the same field access. {@code handle} performs
         * that read in place: the element continues, or the stream ends with the same error the
         * {@code Mono} raised. Ordering and backpressure are unchanged because {@code handle}
         * processes elements one at a time, and the interruption still lands between two chunks
         * rather than after the whole response.
         *
         * @param upstream the streamed elements
         * @param <T> element type
         * @return the same elements, or an {@link InterruptedException} once the flag is set
         */
        private <T> Flux<T> untilInterrupted(Flux<T> upstream) {
            return upstream.handle(
                    (item, sink) -> {
                        if (interruption.isInterrupted()) {
                            sink.error(new InterruptedException("Agent execution interrupted"));
                            return;
                        }
                        sink.next(item);
                    });
        }

        // Check the loaded session before recovery, permission changes or result publication.
        // A fresh message must not consume an outstanding request via the legacy Msg path.
        private void bindToolResume(ToolResume resume, String replyId) {
            String confirmation =
                    resolvePendingRequestReplyId(Msg.METADATA_CONFIRM_REQUEST_REPLY_ID);
            String external =
                    resolvePendingRequestReplyId(Msg.METADATA_EXTERNAL_EXECUTION_REQUEST_REPLY_ID);
            if (resume == ToolResume.NONE) {
                if (!confirmation.isBlank() || !external.isBlank()) {
                    throw new IllegalStateException(
                            "A pending tool request requires a matching reply");
                }
                return;
            }
            String expected = resume == ToolResume.CONFIRMATIONS ? confirmation : external;
            if (expected.isBlank() || !expected.equals(replyId)) {
                throw new IllegalStateException("Reply ID does not match the pending tool request");
            }
            toolResume = resume;
        }

        private boolean reconcileStoppedTools() {
            String undelivered = undeliveredPrompt;
            if (undelivered == null
                    && !replyApplied
                    && currentBatch == null
                    && unanswered.isEmpty()) return false;
            // Keep completed tools in a mixed batch before abandoning its unsent
            // request. A prompt already observed by the step must stay resumable.
            reconcileResumedTools();
            if (undelivered != null) {
                pendingPrompt = null;
                undeliveredPrompt = null;
                abandonToolRequest(undelivered);
            }
            return true;
        }

        private void abandonToolRequest(String replyId) {
            Set<String> pending = MessageUtils.pendingToolUseIds(state.contextMutable());
            if (pending.isEmpty()) {
                throw new IllegalStateException("No pending tool request");
            }
            var asking = askingToolCalls(pending);
            boolean confirming = !asking.isEmpty();
            bindToolResume(
                    confirming ? ToolResume.CONFIRMATIONS : ToolResume.EXTERNAL_RESULTS, replyId);
            // A confirmation may cover only part of the batch.
            interruptInteractions(
                    confirming ? asking.stream().map(ToolUseBlock::getId).toList() : pending,
                    confirming);
            clearPendingRequestReplyId(
                    confirming
                            ? Msg.METADATA_CONFIRM_REQUEST_REPLY_ID
                            : Msg.METADATA_EXTERNAL_EXECUTION_REQUEST_REPLY_ID);
            synthesizeErrorResultsForPendingToolCalls(
                    !confirming && promptReceiver != null
                            ? ToolResultState.INTERRUPTED
                            : ToolResultState.ERROR);
            state.setFinalAnswerRetry(null);
        }

        private void interruptInteractions(Iterable<String> ids, boolean confirming) {
            var recorder = InvocationRecorder.from(rc);
            if (recorder != null) {
                for (String id : ids) {
                    recorder.append(
                            "interaction/resolved",
                            Map.of(
                                    "requestId",
                                    id,
                                    "kind",
                                    confirming ? "confirmation" : "external_execution",
                                    "status",
                                    "interrupted"));
                }
            }
        }

        private Mono<Msg> doCallInner(List<Msg> msgs) {
            var recorder = InvocationRecorder.from(rc);
            if (recorder != null) {
                var answer = recorder.modelAnswer(state);
                if (answer != null) return Mono.just(answer);
            }
            // Graceful-shutdown deduplication: if the agent's session was previously interrupted
            // by shutdown, the client is likely retrying with the same user prompt that already
            // exists in memory. Discard the duplicate input so the agent resumes purely from its
            // saved memory context.
            if (shutdownManager.checkAndClearShutdownInterruptedForState(state)
                    && toolResume == null) {
                log.info(
                        "Detected shutdown-interrupted session for agent {}, discarding duplicate"
                                + " input",
                        getName());
                msgs = List.of();
            }

            if (state.getReturnDirectTurn() != null) {
                boolean resume = state.getReturnDirectTurn().equals(rc.getTurnId());
                state.setReturnDirectTurn(null);
                if (resume) {
                    var messages = state.contextMutable();
                    var calls = MessageUtils.extractRecentToolCalls(messages, getName());
                    var results = new java.util.HashMap<String, ToolResultBlock>();
                    while (!messages.isEmpty()
                            && messages.get(messages.size() - 1)
                                    instanceof ToolResultMessage message) {
                        for (var result : message.getContentBlocks(ToolResultBlock.class))
                            results.put(result.getId(), result);
                        messages.remove(messages.size() - 1);
                    }
                    var pairs =
                            calls.stream()
                                    .map(call -> Map.entry(call, results.get(call.getId())))
                                    .toList();
                    for (var pair : pairs)
                        messages.add(
                                buildReturnDirectPlaceholderMsg(
                                        pair.getKey(),
                                        pair.getValue()
                                                .withState(pair.getValue().completedState())));
                    // A gate veto re-enters reasoning past the acting iteration being
                    // resumed, numbered like the external-results resume below.
                    AgentExecutionPosition position = rc.get(AgentExecutionPosition.class);
                    return finalizeReturnDirect(
                            position == null ? 0 : position.actingIteration(),
                            pairs,
                            state.getReplyId());
                }
            }

            if (opensNewUserTurn(msgs)) {
                // A user message starts a fresh turn: a retry transcript an earlier call left
                // pending belonged to the previous one. Tool results and confirmations go on
                // with the turn instead, wherever the call enters below.
                state.setFinalAnswerRetry(null);
            }

            Set<String> pendingIds = MessageUtils.pendingToolUseIds(state.contextMutable());

            // Explicit resumes must match the session loaded for this call, before recovery
            // can patch pending calls or interpret a duplicate reply as a new turn.
            if (toolResume != null && pendingIds.isEmpty()) {
                throw new IllegalStateException("No pending tool request matches " + toolResume);
            }

            // No pending tools -> normal processing
            if (pendingIds.isEmpty()) {
                addToContext(msgs);
                return coreAgent();
            }

            // Applying caller-supplied results is also an acting continuation. Record it before
            // consuming results, including returnDirect paths that never enter acting().
            AgentExecutionPosition position = rc.get(AgentExecutionPosition.class);
            lastSessionIteration = position == null ? 0 : position.actingIteration();
            if (recorder != null) recorder.resumeStep(lastSessionIteration);

            // Permission HITL: if any pending tool is ASKING, the caller MUST supply
            // ConfirmResults (via Msg.METADATA_CONFIRM_RESULTS) before we can proceed.
            List<ToolUseBlock> asking = askingToolCalls(pendingIds);
            // An SOP may pause between applying a partial reply and reissuing the
            // remaining questions. bindToolResume already excluded a live reply ID.
            if (promptReceiver != null && toolResume == null && msgs.isEmpty()) {
                // If interrupted again, close just the unanswered interactions in this batch.
                // An approved local call can also be pending without an open interaction.
                if (recorder != null && !recorder.initialInteractionIds().isEmpty()) {
                    unanswered = new LinkedHashSet<>(recorder.initialInteractionIds());
                    unanswered.retainAll(pendingIds);
                }
                return resumeAgent();
            }
            if (toolResume == ToolResume.CONFIRMATIONS && asking.isEmpty()) {
                throw new IllegalStateException("No pending tool confirmation");
            }
            if (toolResume == ToolResume.EXTERNAL_RESULTS && !asking.isEmpty()) {
                throw new IllegalStateException("No pending external tool request");
            }
            if (!asking.isEmpty()) {
                return validateAndAcceptConfirmResults(msgs, asking)
                        .then(Mono.defer(this::resumeAgent));
            }

            // Pending-tool-call recovery: auto-patch orphaned pending tool calls with synthetic
            // error results so the agent can continue instead of crashing. This must happen after
            // the permission HITL flow so ASKING tool calls are handled by confirmation first.
            // A failed journal commit can leave a tool declaration but no request
            // to answer. Only the SOP walker has already ruled out a live request.
            if (enablePendingToolRecovery || (promptReceiver != null && toolResume == null)) {
                maybePatchPendingToolCalls(msgs, pendingIds);
                pendingIds = MessageUtils.pendingToolUseIds(state.contextMutable());
                if (pendingIds.isEmpty()) {
                    addToContext(msgs);
                    return executeIteration(lastSessionIteration + 1);
                }
            }

            // Has pending tools but no input -> resume (execute pending tools directly)
            if (msgs == null || msgs.isEmpty()) {
                return resumeAgent();
            }

            // Has pending tools + input -> check if user provided tool results
            List<ToolResultBlock> providedResults =
                    msgs.stream()
                            .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                            .toList();

            if (!providedResults.isEmpty()) {
                // User provided tool results -> validate and add. Correlate the pending
                // tool_use batch with the provided results BEFORE persisting, so a
                // returnDirect short-circuit (same predicate as the in-framework path) can
                // persist the placeholder-shaped tool_result directly. Only a batch resolved
                // entirely by this resume short-circuits; a partially resolved batch (across
                // earlier resumes, or mixed with framework-executed tools) is always fed
                // back to the model.
                List<ToolUseBlock> pendingBatch =
                        MessageUtils.extractPendingToolCalls(state.contextMutable(), getName());
                List<ToolUseBlock> originalBatch =
                        MessageUtils.extractRecentToolCalls(state.contextMutable(), getName());
                String externalReplyId =
                        resolvePendingRequestReplyId(
                                Msg.METADATA_EXTERNAL_EXECUTION_REQUEST_REPLY_ID);
                List<Map.Entry<ToolUseBlock, ToolResultBlock>> externalPairs =
                        pairProvidedToolResults(pendingBatch, providedResults);
                boolean returnDirectResume =
                        !originalBatch.isEmpty()
                                && pendingBatch.size() == originalBatch.size()
                                && externalPairs.size() == pendingBatch.size()
                                && externalPairs.stream().allMatch(this::isReturnDirectToolCall);
                // Validate and publish from the caller's original messages so the
                // ExternalExecutionResultEvent carries the real external results;
                // only what lands in context is placeholder-shaped on a short-circuit.
                // Under a gate, a returnDirect-resume result event is candidate
                // content: it is withheld here and published past the verdict by
                // finalizeReturnDirect — a rejection or replacement never ships the
                // raw results.
                boolean deferResultEvent = returnDirectResume && finalAnswerGateEngine.active();
                Mono<Void> accepted =
                        validateAndAddToolResults(
                                msgs,
                                returnDirectResume ? placeholderToolResultMsgs(msgs) : msgs,
                                pendingIds,
                                !deferResultEvent);
                return accepted.then(
                        Mono.defer(
                                () -> {
                                    if (returnDirectResume) {
                                        return finalizeReturnDirect(
                                                lastSessionIteration,
                                                externalPairs,
                                                externalReplyId,
                                                deferResultEvent ? providedResults : null);
                                    }
                                    return !MessageUtils.pendingToolUseIds(state.contextMutable())
                                                    .isEmpty()
                                            ? resumeAgent()
                                            : executeIteration(lastSessionIteration + 1);
                                }));
            }

            // Recovery was disabled and user did not provide tool results — unrecoverable.
            throw new IllegalStateException(
                    "Pending tool calls exist without results. "
                            + "Enable enablePendingToolRecovery or provide tool results. "
                            + "Pending IDs: "
                            + pendingIds);
        }

        /**
         * Pull all {@link ConfirmResult}s out of the {@link Msg#METADATA_CONFIRM_RESULTS} metadata
         * key across the incoming message list.
         */
        @SuppressWarnings("unchecked")
        private List<ConfirmResult> extractConfirmResults(List<Msg> msgs) {
            if (msgs == null || msgs.isEmpty()) {
                return List.of();
            }
            List<ConfirmResult> collected = new ArrayList<>();
            for (Msg m : msgs) {
                Object raw =
                        m.getMetadata() == null
                                ? null
                                : m.getMetadata().get(Msg.METADATA_CONFIRM_RESULTS);
                if (raw instanceof List<?> list) {
                    for (Object o : list) {
                        if (o instanceof ConfirmResult cr) {
                            collected.add(cr);
                        } else if (o instanceof Map<?, ?>) {
                            collected.add(
                                    JsonUtils.getJsonCodec().convertValue(o, ConfirmResult.class));
                        }
                    }
                }
            }
            return collected;
        }

        /**
         * Validate and accept a permission-HITL resume payload against the currently ASKING tool
         * calls.
         *
         * <p>Permission HITL resumes with one or more confirmations for currently ASKING tool
         * calls. Confirmations may cover a subset of ASKING calls, but no result may reference a
         * stale or unrelated tool call. Once accepted, the normalized results are applied to agent
         * state and the correlated resume event is emitted.
         */
        private Mono<Void> validateAndAcceptConfirmResults(
                List<Msg> msgs, List<ToolUseBlock> asking) {
            List<ConfirmResult> results = extractConfirmResults(msgs);
            if (results.isEmpty()) {
                String pendingSummary =
                        asking.stream()
                                .map(t -> t.getName() + " (id=" + t.getId() + ")")
                                .collect(Collectors.joining(", "));
                throw new IllegalStateException(
                        "Agent is paused for human-in-the-loop confirmation: the following"
                                + " tool call(s) are in ASKING state and need your approval"
                                + " before the agent can continue: ["
                                + pendingSummary
                                + "]. This call supplied no confirmation, so it cannot"
                                + " proceed.\n"
                                + "To resume, send a follow-up message that carries a"
                                + " List<ConfirmResult> under the metadata key \""
                                + Msg.METADATA_CONFIRM_RESULTS
                                + "\", e.g.:\n"
                                + "    UserMessage.builder()\n"
                                + "        .metadata(Map.of(Msg.METADATA_CONFIRM_RESULTS,\n"
                                + "            List.of(new ConfirmResult(true, toolCall))))\n"
                                + "        .build();\n"
                                + "Tip: capture the ToolUseBlocks from the"
                                + " RequireUserConfirmEvent emitted when the agent paused.\n"
                                + "If you did NOT expect a pending confirmation here, a"
                                + " previous run most likely paused on one of these tool calls"
                                + " and persisted that state under the same (agentId,"
                                + " sessionId); start a fresh session, clear the persisted"
                                + " state, or use an in-memory state store to begin clean.");
            }

            Map<String, ToolUseBlock> expected = new LinkedHashMap<>();
            for (ToolUseBlock call : asking) {
                if (call.getId() != null) {
                    expected.put(call.getId(), call);
                }
            }

            Set<String> providedIds = new LinkedHashSet<>();
            List<ConfirmResult> normalized = new ArrayList<>();

            for (ConfirmResult result : results) {
                if (result == null || result.getToolCall() == null) {
                    throw new IllegalStateException(
                            "ConfirmResult and ConfirmResult.toolCall must not be null.");
                }
                ToolUseBlock toolCall = result.getToolCall();
                String toolCallId = toolCall.getId();
                if (toolCallId == null || toolCallId.isEmpty()) {
                    throw new IllegalStateException("ConfirmResult.toolCall.id must not be empty.");
                }
                if (!providedIds.add(toolCallId)) {
                    throw new IllegalStateException(
                            "Duplicate ConfirmResult for tool call ID: " + toolCallId);
                }
                ToolUseBlock original = expected.get(toolCallId);
                if (original == null) {
                    throw new IllegalStateException(
                            "ConfirmResult references non-ASKING tool call ID: "
                                    + toolCallId
                                    + ". Expected: "
                                    + expected.keySet());
                }
                if (toolResume == ToolResume.CONFIRMATIONS
                        && !Objects.equals(toolCall.getName(), original.getName())) {
                    throw new IllegalStateException(
                            "Confirmation changed the tool for " + toolCallId);
                }
                normalized.add(result);
            }

            String replyId = resolvePendingRequestReplyId(Msg.METADATA_CONFIRM_REQUEST_REPLY_ID);
            if (replyId.isEmpty()) {
                replyId = UUID.randomUUID().toString().replace("-", "");
                log.warn("Missing confirmation reply id; generated fallback {}", replyId);
            }
            var decision = new UserConfirmResultEvent(replyId, normalized);
            if (toolResume == null) {
                publishEvent(decision);
                clearPendingRequestReplyId(Msg.METADATA_CONFIRM_REQUEST_REPLY_ID);
                applyConfirmResults(normalized, replyId, this::publishEvent);
                return Mono.empty();
            }
            List<AgentEvent> events = new ArrayList<>();
            events.add(decision);
            clearPendingRequestReplyId(Msg.METADATA_CONFIRM_REQUEST_REPLY_ID);
            applyConfirmResults(normalized, replyId, events::add);
            unanswered = new LinkedHashSet<>(expected.keySet());
            unanswered.removeAll(providedIds);
            markReplyApplied();
            events.forEach(this::recordEvent);
            return commitReply(events);
        }

        /** Resolve the reply id for the pending HITL request stored on the last assistant message. */
        private String resolvePendingRequestReplyId(String metadataKey) {
            Msg requestMsg = MessageUtils.lastAssistantMessage(state.contextMutable());
            if (requestMsg == null || requestMsg.getMetadata() == null) {
                return "";
            }
            Object raw = requestMsg.getMetadata().get(metadataKey);
            return raw instanceof String s ? s : "";
        }

        /**
         * Persist the reply id for a pending HITL request on the live assistant message.
         *
         * <p>The assistant message owns the paused {@link ToolUseBlock}s, so storing the correlation
         * metadata there lets the next call recover it from session state.
         */
        private void persistPendingRequestReplyId(String metadataKey, String replyId) {
            Msg lastAssistant = MessageUtils.lastAssistantMessage(state.contextMutable());
            if (lastAssistant == null) {
                return;
            }
            Map<String, Object> metadata = new HashMap<>(lastAssistant.getMetadata());
            metadata.put(metadataKey, replyId);
            MessageUtils.replaceLastMessageByRole(
                    state.contextMutable(),
                    MsgRole.ASSISTANT,
                    lastAssistant.withMetadata(metadata));
            if (promptReceiver != null) undeliveredPrompt = replyId;
        }

        /** Remove HITL correlation metadata after the resume payload is accepted. */
        private void clearPendingRequestReplyId(String metadataKey) {
            Msg lastAssistant = MessageUtils.lastAssistantMessage(state.contextMutable());
            if (lastAssistant == null || lastAssistant.getMetadata() == null) {
                return;
            }
            if (!lastAssistant.getMetadata().containsKey(metadataKey)) {
                return;
            }
            Map<String, Object> metadata = new HashMap<>(lastAssistant.getMetadata());
            metadata.remove(metadataKey);
            MessageUtils.replaceLastMessageByRole(
                    state.contextMutable(),
                    MsgRole.ASSISTANT,
                    lastAssistant.withMetadata(metadata));
        }

        /**
         * Apply user confirmation results to the ASKING tool calls in context.
         *
         * <p>For each result:
         * <ul>
         *   <li>{@code confirmed == true}: replace the ASKING ToolUseBlock with the (possibly
         *       modified) one from the result, set state to {@link ToolCallState#ALLOWED}, and
         *       register any attached {@link PermissionRule}s with the engine.</li>
         *   <li>{@code confirmed == false}: write a DENIED {@link ToolResultBlock} to context so
         *       the tool will no longer be pending on resume, using the user-supplied
         *       {@link ConfirmResult#getReason() reason} when present, and publish the complete
         *       tool-result event lifecycle.</li>
         * </ul>
         */
        private void applyConfirmResults(
                List<ConfirmResult> results, String replyId, Consumer<AgentEvent> publish) {
            // Replace ASKING ToolUseBlocks with possibly-modified ones from the user, and
            // promote them to ALLOWED. Collect denied ones for separate handling.
            List<Map.Entry<ToolUseBlock, String>> deniedToolCalls = new ArrayList<>();
            Map<String, ToolUseBlock> replacements = new HashMap<>();
            for (ConfirmResult r : results) {
                ToolUseBlock target = r.getToolCall();
                if (target == null) {
                    continue;
                }
                if (r.isConfirmed()) {
                    replacements.put(target.getId(), target.withState(ToolCallState.ALLOWED));
                    if (r.getRules() != null) {
                        List<PermissionRule> accepted = new ArrayList<>();
                        for (PermissionRule rule : r.getRules()) {
                            if (rule != null) {
                                permissionEngine.addRule(rule);
                                accepted.add(rule);
                            }
                        }
                        // Persist the accepted rules into the session state so
                        // they survive the next call boundary: with a state
                        // store configured, every call rebuilds the engine from
                        // the stored permission context, so engine-only
                        // additions are lost (issue #3369).
                        if (!accepted.isEmpty()) {
                            state.setPermissionContext(
                                    state.getPermissionContext().withAddedRules(accepted));
                        }
                    }
                } else {
                    String reason = r.getReason();
                    deniedToolCalls.add(
                            Map.entry(
                                    target,
                                    reason == null || reason.isBlank()
                                            ? PERMISSION_DENIED_BY_USER
                                            : reason));
                }
            }
            MessageUtils.replaceToolUseBlocks(state.contextMutable(), replacements);
            for (Map.Entry<ToolUseBlock, String> entry : deniedToolCalls) {
                ToolUseBlock denied = entry.getKey();
                String reasonText = entry.getValue();
                ToolResultBlock deniedResult =
                        ToolResultBlock.text(reasonText)
                                .withIdAndName(denied.getId(), denied.getName())
                                .withState(ToolResultState.DENIED);
                Msg deniedMsg =
                        ToolResultMessageBuilder.buildToolResultMsg(
                                deniedResult, denied, getName());
                state.contextMutable().add(deniedMsg);
                deniedToolResultEvents(denied, replyId, reasonText).forEach(publish);
            }
        }

        /** Build the complete DENIED tool-result lifecycle for any permission-denial path. */
        private List<AgentEvent> deniedToolResultEvents(
                ToolUseBlock toolCall, String replyId, String reason) {
            return List.of(
                    new ToolResultStartEvent(replyId, toolCall.getId(), toolCall.getName()),
                    new ToolResultTextDeltaEvent(
                            replyId, toolCall.getId(), toolCall.getName(), reason),
                    new ToolResultEndEvent(
                            replyId, toolCall.getId(), toolCall.getName(), ToolResultState.DENIED));
        }

        private void maybePatchPendingToolCalls(List<Msg> msgs, Set<String> pendingIds) {
            if (pendingIds.isEmpty()) {
                return;
            }
            if (msgs == null || msgs.isEmpty()) {
                return;
            }
            boolean userProvidedResults =
                    msgs.stream().anyMatch(m -> m.hasContentBlocks(ToolResultBlock.class));
            if (userProvidedResults) {
                return;
            }
            Msg lastAssistant = MessageUtils.lastAssistantMessage(state.contextMutable());
            if (lastAssistant == null) {
                return;
            }
            List<ToolUseBlock> pendingToolCalls =
                    lastAssistant.getContentBlocks(ToolUseBlock.class).stream()
                            .filter(toolUse -> pendingIds.contains(toolUse.getId()))
                            .filter(toolUse -> toolUse.getState() != ToolCallState.ASKING)
                            .toList();
            if (pendingToolCalls.isEmpty()) {
                return;
            }
            log.warn(
                    "Pending tool calls detected without results, auto-generating error results."
                            + " Pending IDs: {}",
                    pendingToolCalls.stream().map(ToolUseBlock::getId).toList());
            for (ToolUseBlock toolCall : pendingToolCalls) {
                ToolResultBlock errorResult =
                        ToolResultBlock.error(
                                toolCall.getId(),
                                "Previous tool execution failed or was interrupted. Tool: "
                                        + toolCall.getName());
                Msg toolResultMsg =
                        ToolResultMessageBuilder.buildToolResultMsg(
                                errorResult, toolCall, getName());
                state.contextMutable().add(toolResultMsg);
                log.info(
                        "Auto-generated error result for pending tool call: {} ({})",
                        toolCall.getName(),
                        toolCall.getId());
            }
        }

        /**
         * Synthesize error {@link ToolResultBlock}s for pending tool calls in the last assistant
         * message that have no matching results.
         *
         * <p>Called from {@link ReActAgent#handleInterrupt} before the recovery message is
         * appended, so that an interrupt signalled between reasoning (which writes the assistant
         * {@code tool_use}) and acting (which would produce the tool results) does not persist a
         * {@link ToolUseBlock} with no matching {@link ToolResultBlock}. Without this, the next
         * resumed run inherits an inconsistent context and providers may return an empty response.
         *
         * <p>Must run <em>before</em> the recovery message is added, otherwise that recovery
         * message becomes the last assistant message and pending-tool detection no longer
         * detects the pending calls.
         */
        private void synthesizeErrorResultsForPendingToolCalls(ToolResultState outcome) {
            List<ToolUseBlock> pendingToolCalls =
                    MessageUtils.extractPendingToolCalls(state.contextMutable(), getName());
            if (pendingToolCalls.isEmpty()) {
                return;
            }
            for (ToolUseBlock toolCall : pendingToolCalls) {
                ToolResultBlock errorResult =
                        ToolResultBlock.error(
                                        toolCall.getId(),
                                        "Tool execution was interrupted before it could run. Tool: "
                                                + toolCall.getName())
                                .withState(outcome);
                Msg toolResultMsg =
                        ToolResultMessageBuilder.buildToolResultMsg(
                                errorResult, toolCall, getName());
                state.contextMutable().add(toolResultMsg);
                log.info(
                        "Synthesized interrupted-result for pending tool call: {} ({})",
                        toolCall.getName(),
                        toolCall.getId());
            }
        }

        void publishEvent(AgentEvent event) {
            recordEvent(event);
            emitEvent(event);
        }

        private void recordEvent(AgentEvent event) {
            if (event.getSource() == null || event.getSource().isBlank())
                event.withExecution(executionIdentity);
            InvocationRecorder recorder = InvocationRecorder.from(rc);
            if (recorder != null) recorder.observe(event);
            for (MiddlewareBase middleware :
                    middlewaresAt(MiddlewareBase.ExtensionPoint.ON_AGENT_EVENT)) {
                try {
                    middleware.onAgentEvent(ReActAgent.this, rc, event);
                } catch (Exception error) {
                    log.warn("Agent event observer threw an exception, ignoring", error);
                }
            }
        }

        private void emitEvent(AgentEvent event) {
            FluxSink<AgentEvent> sink = eventSink;
            if (sink != null) {
                sink.next(event);
            } else if (externalEventEmitter != null) {
                externalEventEmitter.emit(event);
            }
        }

        /**
         * Validate input messages when there are pending tool calls, then add to context.
         *
         * <p>Validation rules:
         * <ul>
         *   <li>Empty input: no-op (will proceed to acting)</li>
         *   <li>No tool results: throw error</li>
         *   <li>Has tool results: validate IDs match pending, no duplicates</li>
         *   <li>Partial results + text content: throw error (text only allowed when all tools
         *       completed)</li>
         * </ul>
         *
         * <p>Validation and the published {@link ExternalExecutionResultEvent} always reflect
         * {@code msgs} as the caller supplied them; {@code msgsToPersist} is what lands in
         * context and may differ only on a returnDirect short-circuit, where the tool results
         * are replaced with placeholder-shaped copies. The pending reply id is resolved and
         * cleared either way; with {@code publishResultEvent} false the result event is
         * recorded but not emitted — the caller emits it past a gate's verdict.
         *
         * @param msgs The input messages to validate and publish
         * @param msgsToPersist The messages to add to context (may be placeholder-substituted)
         * @param pendingIds The set of pending tool use IDs
         * @param publishResultEvent whether the {@link ExternalExecutionResultEvent} is emitted
         *     now; {@code false} only records it, for the caller to emit later
         * @throws IllegalStateException if validation fails
         */
        private Mono<Void> validateAndAddToolResults(
                List<Msg> msgs,
                List<Msg> msgsToPersist,
                Set<String> pendingIds,
                boolean publishResultEvent) {
            if (msgs == null || msgs.isEmpty()) {
                return Mono.empty();
            }

            List<ToolResultBlock> results =
                    msgs.stream()
                            .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                            .toList();

            if (results.isEmpty()) {
                throw new IllegalStateException(
                        "Cannot add messages without tool results when pending tool calls exist. "
                                + "Pending IDs: "
                                + pendingIds);
            }

            // Check for duplicate IDs
            Set<String> providedIds = new HashSet<>();
            for (ToolResultBlock r : results) {
                if (!providedIds.add(r.getId())) {
                    throw new IllegalStateException("Duplicate tool result ID: " + r.getId());
                }
            }

            // Check all provided IDs match pending IDs
            Set<String> invalidIds =
                    providedIds.stream()
                            .filter(id -> !pendingIds.contains(id))
                            .collect(Collectors.toSet());
            if (!invalidIds.isEmpty()) {
                throw new IllegalStateException(
                        "Invalid tool result IDs: " + invalidIds + ". Expected: " + pendingIds);
            }

            // Check for non-ToolResultBlock content
            boolean hasTextContent =
                    msgs.stream()
                            .flatMap(m -> m.getContent().stream())
                            .anyMatch(block -> !(block instanceof ToolResultBlock));

            // If only partial results provided, text content is not allowed
            boolean isPartialResults = !providedIds.containsAll(pendingIds);
            if (isPartialResults && hasTextContent) {
                throw new IllegalStateException(
                        "Cannot include text content when providing partial tool results. "
                                + "Provided: "
                                + providedIds
                                + ", Pending: "
                                + pendingIds);
            }
            String replyId =
                    resolvePendingRequestReplyId(Msg.METADATA_EXTERNAL_EXECUTION_REQUEST_REPLY_ID);
            ExternalExecutionResultEvent event = new ExternalExecutionResultEvent(replyId, results);
            if (toolResume == null && !replyId.isEmpty()) {
                // A gate defers only the public emission of a returnDirect resume: the journal
                // must record the supplied results whatever the verdict turns out to be.
                if (publishResultEvent) {
                    publishEvent(event);
                } else {
                    recordEvent(event);
                }
            }
            if (!replyId.isEmpty()) {
                clearPendingRequestReplyId(Msg.METADATA_EXTERNAL_EXECUTION_REQUEST_REPLY_ID);
            }
            state.contextMutable().addAll(msgsToPersist);
            if (toolResume != null) {
                unanswered = new LinkedHashSet<>(pendingIds);
                unanswered.removeAll(providedIds);
                markReplyApplied();
                recordEvent(event);
            }
            // Capture the acting continuation before the next iteration advances its Step.
            // The host commits this checkpoint with result application, never just receipt.
            var recorder = InvocationRecorder.from(rc);
            if (recorder != null) recorder.captureState(state, "external_results_applied");
            return toolResume == null
                    ? Mono.empty()
                    : commitReply(publishResultEvent ? List.of(event) : List.of());
        }

        /**
         * Correlate the pending tool_use batch (in declaration order) with the tool results
         * supplied by the caller, aligned by id. Returns only the pairs that have a matching
         * result; a partial supply yields fewer pairs than the batch.
         */
        private List<Map.Entry<ToolUseBlock, ToolResultBlock>> pairProvidedToolResults(
                List<ToolUseBlock> pendingBatch, List<ToolResultBlock> providedResults) {
            Map<String, ToolResultBlock> resultsById = new HashMap<>();
            for (ToolResultBlock result : providedResults) {
                resultsById.put(result.getId(), result);
            }
            List<Map.Entry<ToolUseBlock, ToolResultBlock>> pairs = new ArrayList<>();
            for (ToolUseBlock toolUse : pendingBatch) {
                ToolResultBlock result = resultsById.get(toolUse.getId());
                if (result != null) {
                    String name = result.getName();
                    if (toolResume == ToolResume.EXTERNAL_RESULTS
                            && name != null
                            && !name.isBlank()
                            && !name.equals(toolUse.getName())) {
                        throw new IllegalStateException(
                                "External result changed the tool for " + toolUse.getId());
                    }
                    pairs.add(Map.entry(toolUse, result));
                }
            }
            return pairs;
        }

        /**
         * Build placeholder-shaped copies of the caller-supplied messages for a returnDirect
         * short-circuit: every {@link ToolResultBlock}'s output is replaced with the
         * returnDirect placeholder sentence (id/name preserved, state normalized via {@link
         * ToolResultBlock#completedState()} like the in-framework path) while
         * non-tool-result content passes through unchanged. New {@link Msg}s are built — the
         * caller's objects are never mutated — keeping the context invariant {@code [tool_use,
         * tool_result(placeholder), assistant(full result)]}.
         */
        private List<Msg> placeholderToolResultMsgs(List<Msg> msgs) {
            List<Msg> replaced = new ArrayList<>(msgs.size());
            for (Msg msg : msgs) {
                replaced.add(
                        msg.withContent(
                                msg.getContent().stream()
                                        .map(this::placeholderToolResultContent)
                                        .toList()));
            }
            return replaced;
        }

        private ContentBlock placeholderToolResultContent(ContentBlock block) {
            if (!(block instanceof ToolResultBlock result)) {
                return block;
            }
            return placeholderResultBlock(
                    result.getId(), result.getName(), result.completedState());
        }

        /**
         * Whether the caller's input opens a new user turn: it carries a user message that is
         * neither a tool result nor a confirmation. Such a message — a question handed over
         * again by a regenerate included — ends whatever retry was still pending; results and
         * confirmations go on with the turn.
         *
         * @param msgs the input of the call about to run
         * @return whether a user message enters the conversation
         */
        private boolean opensNewUserTurn(List<Msg> msgs) {
            if (msgs == null) {
                return false;
            }
            return msgs.stream().anyMatch(CallExecution::isUserText);
        }

        private static boolean isUserText(Msg message) {
            return message.getRole() == MsgRole.USER
                    && !message.hasContentBlocks(ToolResultBlock.class)
                    && (message.getMetadata() == null
                            || !message.getMetadata().containsKey(Msg.METADATA_CONFIRM_RESULTS));
        }

        /**
         * Add messages to the agent state context if not null.
         *
         * @param msgs The messages to add
         */
        private void addToContext(List<Msg> msgs) {
            if (msgs != null) {
                state.contextMutable().addAll(msgs);
            }
        }

        // ==================== Core ReAct Loop ====================

        private sealed interface LoopState permits ReasoningStep, ActingStep, LoopDone {}

        private record ReasoningStep(int iteration, boolean ignoreMaxIters) implements LoopState {}

        private record ActingStep(int iteration) implements LoopState {}

        private record LoopDone(Msg message) implements LoopState {}

        /**
         * Entry point for reasoning, optionally continuing a durable host's iteration budget.
         */
        private Mono<Msg> coreAgent() {
            AgentExecutionPosition position = rc.get(AgentExecutionPosition.class);
            return executeIteration(position == null ? 0 : position.reasoningIteration());
        }

        /**
         * Resume entry point when pending tool calls remain from a previous turn:
         * jumps directly into the acting phase without another reasoning step.
         */
        private Mono<Msg> resumeAgent() {
            return runLoop(new ActingStep(lastSessionIteration));
        }

        private int lastSessionIteration;

        private Mono<Msg> executeIteration(int iter) {
            return runLoop(new ReasoningStep(iter, false));
        }

        /**
         * Re-enters the loop at a reasoning step for a final-answer gate retry and runs it to
         * this call's terminal message. The step ignores {@code maxIters}, so a retry is never
         * cut short by the iteration budget; the steps after a tool call are bounded again.
         * Package-private on purpose — the per-call {@code FinalAnswerGateEngine} reaches the
         * loop only through here, because {@link #reasoning(int, boolean)} yields the phase
         * that follows, not the terminal message a retry caller needs. A retry consulted
         * inside a running phase starts a nested loop, bounded by the retry fuse; each loop
         * still subscribes to one phase at a time.
         *
         * @param iter the reasoning iteration to re-enter at
         * @return the terminal message of the re-entered loop
         */
        Mono<Msg> retryFromReasoning(int iter) {
            return runLoop(new ReasoningStep(iter, true));
        }

        private Mono<Msg> runLoop(LoopState first) {
            return Mono.defer(
                    () -> {
                        AtomicReference<LoopState> current = new AtomicReference<>(first);
                        // Repeat subscribes to one phase at a time without nesting subscriptions.
                        return Mono.defer(() -> runPhase(current.get()))
                                .defaultIfEmpty(new LoopDone(null))
                                .doOnNext(current::set)
                                .repeat(() -> !(current.get() instanceof LoopDone))
                                .ofType(LoopDone.class)
                                .single()
                                .flatMap(done -> Mono.justOrEmpty(done.message()));
                    });
        }

        private Mono<LoopState> runPhase(LoopState phase) {
            if (phase instanceof ReasoningStep step) {
                return reasoning(step.iteration(), step.ignoreMaxIters());
            }
            if (phase instanceof ActingStep step) {
                return acting(step.iteration());
            }
            throw new IllegalStateException("Cannot run a completed ReAct loop");
        }

        /**
         * Execute the reasoning phase.
         *
         * <p>This method streams from the model, accumulates chunks, notifies hooks, and
         * decides whether to continue to acting or return early (HITL stop, gotoReasoning, or finished).
         *
         * @param iter Current iteration number
         * @param ignoreMaxIters If true, skip maxIters check (for gotoReasoning and the
         * structured-output forced retries)
         * @return Mono containing the next phase or terminal result
         */
        private Mono<LoopState> reasoning(int iter, boolean ignoreMaxIters) {
            return hostBoundary(rc, state, AgentExecutionHost.Boundary.REASONING)
                    .then(Mono.defer(() -> reasoningAtBoundary(iter, ignoreMaxIters)));
        }

        private Mono<LoopState> reasoningAtBoundary(int iter, boolean ignoreMaxIters) {
            currentBatch = null;
            lastSessionIteration = iter;
            // Check maxIters unless ignoreMaxIters is set
            if (!ignoreMaxIters && iter >= maxIters) {
                InvocationRecorder recorder = InvocationRecorder.from(rc);
                if (recorder != null) recorder.finalizationStep();
                return summarizing().map(LoopDone::new);
            }

            InvocationRecorder recorder = InvocationRecorder.from(rc);
            if (recorder != null) recorder.step(iter);
            ReasoningContext context = new ReasoningContext(getName());
            toolsAllowedInRound = false;

            return checkInterrupted()
                    .then(
                            Mono.defer(
                                    () ->
                                            hookDispatcher.firePreReasoning(
                                                    state.contextMutable(),
                                                    systemMsg,
                                                    getModel(rc).getModelName())))
                    .flatMap(
                            event -> {
                                GenerateOptions options =
                                        event.getEffectiveGenerateOptions() != null
                                                ? event.getEffectiveGenerateOptions()
                                                : buildGenerateOptions();
                                if (nativeResponseFormat != null && soTool == null) {
                                    options =
                                            GenerateOptions.mergeOptions(
                                                    GenerateOptions.builder()
                                                            .responseFormat(nativeResponseFormat)
                                                            .build(),
                                                    options);
                                }
                                // Force generate_response when the previous round finished
                                // without calling it. Mutually exclusive with nativeResponseFormat
                                // above: soForceToolChoiceCount is only set on the fallback path
                                // (soTool != null), where nativeResponseFormat is always null.
                                if (soForceToolChoiceCount > 0
                                        && soTool != null
                                        && getModel(rc).supportsToolChoiceSpecific()) {
                                    options =
                                            GenerateOptions.mergeOptions(
                                                    GenerateOptions.builder()
                                                            .toolChoice(
                                                                    new ToolChoice.Specific(
                                                                            STRUCTURED_OUTPUT_TOOL_NAME))
                                                            .build(),
                                                    options);
                                }
                                List<Msg> modelInput =
                                        MessageUtils.prependSystemMessage(
                                                event.getInputMessages(), event.getSystemMessage());
                                List<ToolSchema> tools =
                                        activeToolkit.getToolSchemas(
                                                state.getToolContext().getActivatedGroups(),
                                                toolRequestConfig,
                                                rc.get(CapabilitySurface.class));
                                // Per-call structured-output tool: expose generate_response to the
                                // model for this call only (not registered on the shared toolkit).
                                if (soTool != null) {
                                    tools = new ArrayList<>(tools);
                                    tools.add(
                                            ToolSchema.builder()
                                                    .name(soTool.getName())
                                                    .description(soTool.getDescription())
                                                    .parameters(soTool.getParameters())
                                                    .strict(soTool.getStrict())
                                                    .outputSchema(soTool.getOutputSchema())
                                                    .build());
                                }
                                Function<ReasoningInput, Flux<AgentEvent>> reasoningCore =
                                        ri ->
                                                reasoningStream(
                                                        context,
                                                        ri.messages(),
                                                        ri.tools(),
                                                        ri.options());
                                Flux<AgentEvent> stream =
                                        MiddlewareChain.build(
                                                        middlewaresAt(
                                                                MiddlewareBase.ExtensionPoint
                                                                        .ON_REASONING),
                                                        ReActAgent.this,
                                                        rc,
                                                        MiddlewareBase::onReasoning,
                                                        reasoningCore)
                                                .apply(
                                                        new ReasoningInput(
                                                                modelInput, tools, options));
                                // Track any RequestStopEvent emitted by middlewares while still
                                // exhausting the stream. Publish at the outer reasoning boundary
                                // so events added by onReasoning middlewares are forwarded too.
                                AtomicReference<RequestStopEvent> stopRequested =
                                        new AtomicReference<>();
                                return stream.doOnNext(finalAnswerGateEngine::publishEvent)
                                        .doOnNext(
                                                ev -> {
                                                    if (ev instanceof RequestStopEvent rs) {
                                                        stopRequested.compareAndSet(null, rs);
                                                    }
                                                })
                                        .then(
                                                Mono.defer(
                                                        () -> {
                                                            Msg finalMsg =
                                                                    context.buildFinalMessage();
                                                            finalAnswerGateEngine.accumulateUsage(
                                                                    context.getChatUsage());
                                                            RequestStopEvent rs =
                                                                    stopRequested.get();
                                                            if (rs != null && finalMsg != null) {
                                                                // Persist the reasoning message
                                                                // before
                                                                // returning so the next call can
                                                                // resume
                                                                // from pending tool calls.
                                                                state.contextMutable()
                                                                        .add(finalMsg);
                                                                return reasoningApplied(iter, null)
                                                                        .thenReturn(
                                                                                finalMsg
                                                                                        .withGenerateReason(
                                                                                                rs
                                                                                                        .getGenerateReason()));
                                                            }
                                                            return Mono.justOrEmpty(finalMsg);
                                                        }));
                            })
                    .onErrorResume(
                            InterruptedException.class,
                            error -> {
                                Msg msg = context.buildFinalMessage();
                                if (msg != null) {
                                    boolean discard =
                                            interruption.getSource() == InterruptSource.SYSTEM
                                                    && shutdownManager
                                                                    .getConfig()
                                                                    .partialReasoningPolicy()
                                                            == PartialReasoningPolicy.DISCARD;
                                    if (!discard) {
                                        state.contextMutable().add(msg);
                                    }
                                }
                                return Mono.error(error);
                            })
                    .flatMap(
                            msg -> {
                                // Short-circuit: middleware requested stop during reasoning. The
                                // msg
                                // is already persisted to context and tagged with the correct
                                // GenerateReason; skip legacy postReasoning hook.
                                if (msg.getGenerateReason()
                                                == GenerateReason.MIDDLEWARE_STOP_REQUESTED
                                        || msg.getGenerateReason()
                                                == GenerateReason.PERMISSION_ASKING) {
                                    return Mono.just(new LoopDone(msg));
                                }
                                return runPostReasoningPipeline(msg, iter);
                            });
        }

        @SuppressWarnings("deprecation")
        private Mono<LoopState> runPostReasoningPipeline(Msg msg, int iter) {
            return hookDispatcher
                    .firePostReasoning(msg, getModel(rc).getModelName())
                    .flatMap(
                            event -> {
                                Msg eventMsg = event.getReasoningMessage();
                                // The message lands per-branch below — a terminal candidate
                                // only after the final-answer gate verdict — so the recorder's
                                // "decision applied" bookkeeping is deferred with it: running
                                // it here would settle a resumed model call before its result
                                // is in memory.
                                Mono<Void> applied =
                                        Mono.defer(
                                                () ->
                                                        eventMsg == null
                                                                ? Mono.empty()
                                                                : reasoningApplied(iter, null));

                                // HITL stop
                                if (event.isStopRequested()) {
                                    if (eventMsg == null) {
                                        return Mono.empty();
                                    }
                                    state.contextMutable().add(eventMsg);
                                    Msg stopped =
                                            eventMsg.withGenerateReason(
                                                    GenerateReason.REASONING_STOP_REQUESTED);
                                    return applied.thenReturn(new LoopDone(stopped));
                                }

                                // gotoReasoning requested (e.g., by a PostReasoning hook)
                                if (event.isGotoReasoningRequested()) {
                                    if (eventMsg != null) {
                                        state.contextMutable().add(eventMsg);
                                    }
                                    List<Msg> gotoMsgs = event.getGotoReasoningMsgs();
                                    if (gotoMsgs != null) {
                                        state.contextMutable().addAll(gotoMsgs);
                                    }
                                    return applied.thenReturn(new ReasoningStep(iter + 1, true));
                                }

                                // Check finish conditions
                                if (isFinished(eventMsg)) {
                                    // Structured output still pending: force the model to call
                                    // generate_response. Retry up to 3 times, then give up to
                                    // avoid a deadlock loop when the model refuses to call it.
                                    // The final-answer gate only fires on the attempt that is
                                    // actually returned, so an accept is never undone by a
                                    // forced retry.
                                    if (soTool != null && !soCompleted) {
                                        if (soForceToolChoiceCount < 3) {
                                            soForceToolChoiceCount++;
                                            log.debug(
                                                    "Structured output still pending after finish;"
                                                            + " forcing retry {} (agent={}#{})",
                                                    soForceToolChoiceCount,
                                                    getAgentId(),
                                                    getName());
                                            // Persist this round's refusal like any other
                                            // finished round, so the forced retry sees the
                                            // model's own prior answer in context.
                                            if (eventMsg != null) {
                                                state.contextMutable().add(eventMsg);
                                            }
                                            // ignoreMaxIters is deliberate: a forced retry
                                            // must not be cut short by maxIters (e.g. a
                                            // maxIters=1 caller still gets the pending
                                            // generate_response), and the total extra model
                                            // calls stay bounded by the 3-retry ceiling above.
                                            return applied.thenReturn(
                                                    new ReasoningStep(iter + 1, true));
                                        }
                                        log.warn(
                                                "Structured output tool '{}' not called after {} "
                                                        + "forced retries; finishing without "
                                                        + "structured data (agent={}#{})",
                                                STRUCTURED_OUTPUT_TOOL_NAME,
                                                soForceToolChoiceCount,
                                                getAgentId(),
                                                getName());
                                    }
                                    if (eventMsg == null) {
                                        return Mono.empty();
                                    }
                                    IncompleteTaskSummary incompleteSummary =
                                            incompleteTaskContinuationTarget(eventMsg, iter);
                                    if (incompleteSummary != null) {
                                        incompleteTaskContinuations++;
                                        consecutiveIncompleteTaskContinuations++;
                                        log.warn(
                                                "Incomplete task list on text-only stop; nudging"
                                                        + " continuation (model={}, iter={},"
                                                        + " nudge={}/{}, inProgress={},"
                                                        + " pending={})",
                                                getModel(rc).getModelName(),
                                                iter,
                                                incompleteTaskContinuations,
                                                maxIncompleteTaskContinuations,
                                                incompleteSummary.inProgressCount(),
                                                incompleteSummary.pendingCount());
                                        state.contextMutable().add(eventMsg);
                                        state.contextMutable()
                                                .add(
                                                        buildIncompleteTaskContinuationReminder(
                                                                incompleteSummary));
                                        return applied.then(checkInterrupted())
                                                .thenReturn(new ReasoningStep(iter + 1, false));
                                    }
                                    // The gate consults before the terminal message lands, so a
                                    // replacement is what the session keeps. Native structured
                                    // output is wrapped inside the accept transform: a wrap failure
                                    // fails the round before anything ships.
                                    boolean nativeOutput = nativeResponseFormat != null;
                                    return finalAnswerGateEngine
                                            .gate(
                                                    eventMsg,
                                                    iter,
                                                    FinishReason.FINAL_ANSWER,
                                                    nativeOutput
                                                            ? this::validateNativeAnswer
                                                            : Mono::just,
                                                    null,
                                                    nativeOutput,
                                                    this::reasoningApplied)
                                            .map(LoopDone::new);
                                }

                                // Non-terminal round: persist the reasoning message, then act.
                                if (eventMsg != null) {
                                    state.contextMutable().add(eventMsg);
                                }

                                // Empty final response: no tool calls and no visible content
                                // (e.g. a reasoning model that wrote its whole answer into the
                                // reasoning channel and left the content channel empty). Loop
                                // back to reasoning with a synthetic reminder.
                                if (!MessageUtils.hasToolCalls(eventMsg)) {
                                    log.warn(
                                            "Final response has no visible content (empty reply),"
                                                    + " model: {}, iter: {}",
                                            getModel(rc).getModelName(),
                                            iter);
                                    state.contextMutable().add(buildEmptyResponseReminder());
                                }

                                // Continue to acting
                                return applied.then(checkInterrupted())
                                        .thenReturn(new ActingStep(iter));
                            });
        }

        private Mono<Void> reasoningApplied(int iteration, Msg answer) {
            InvocationRecorder recorder = InvocationRecorder.from(rc);
            if (recorder == null) return Mono.empty();
            boolean deferred = recorder.pendingModelCallId() != null;
            // Only a host that implements model recovery can consume this continuation.
            recorder.reasoningCompleted(
                    iteration, rc.get(ModelInvocation.class) == null ? null : answer);
            return deferred ? recorder.checkpoint(state, "model_result_applied") : Mono.empty();
        }

        /**
         * Stream fine-grained {@link AgentEvent}s from a model call during reasoning.
         *
         * <p>Emits: {@link ModelCallStartEvent} → block start/delta/end events → {@link
         * ModelCallEndEvent}. The provided {@link ReasoningContext} is used to accumulate chunks
         * (for building the final {@link Msg}) and to notify legacy {@link Hook}s.
         *
         * @param context   reasoning context for chunk accumulation
         * @param messages  the messages to send to the model
         * @param tools     the tool schemas available
         * @param options   generation options
         * @return event stream from a single model call
         */
        Flux<AgentEvent> reasoningStream(
                ReasoningContext context,
                List<Msg> messages,
                List<ToolSchema> tools,
                GenerateOptions options) {

            Function<ModelCallInput, Flux<AgentEvent>> modelCallCore =
                    mci ->
                            hostBoundary(rc, state, AgentExecutionHost.Boundary.MODEL)
                                    .thenMany(
                                            Flux.defer(() -> modelCallStream(context, mci, true)));

            StringBuilder transformedText = new StringBuilder();
            AtomicBoolean sawTransformedTextDelta = new AtomicBoolean(false);
            return MiddlewareChain.build(
                            middlewaresAt(MiddlewareBase.ExtensionPoint.ON_MODEL_CALL),
                            ReActAgent.this,
                            rc,
                            MiddlewareBase::onModelCall,
                            modelCallCore)
                    .apply(
                            new ModelCallInput(
                                    messages,
                                    tools,
                                    options,
                                    modelForCall(
                                            rc,
                                            ModelRequestPreparer.Purpose.REASONING,
                                            finalAnswerGateEngine::publishEvent)))
                    .doOnNext(
                            event -> {
                                if (event instanceof TextBlockDeltaEvent textDelta) {
                                    sawTransformedTextDelta.set(true);
                                    if (textDelta.getDelta() != null) {
                                        transformedText.append(textDelta.getDelta());
                                    }
                                }
                            })
                    .doOnTerminate(
                            () -> {
                                if (sawTransformedTextDelta.get()
                                        || !context.getAccumulatedText().isEmpty()) {
                                    context.replaceAccumulatedText(transformedText.toString());
                                }
                            });
        }

        private Flux<AgentEvent> modelCallStream(
                ReasoningContext context, ModelCallInput mci, boolean withToolEvents) {

            return Flux.defer(
                    () -> {
                        String callId = UUID.randomUUID().toString().replace("-", "");
                        return prepareRequest(
                                        appendTransientSoToolReminder(appendPendingRetry(mci)),
                                        callId,
                                        ModelRequestPreparer.Purpose.REASONING)
                                .flatMapMany(
                                        prepared ->
                                                preparedModelCallStream(
                                                        context, prepared, withToolEvents, callId));
                    });
        }

        private Mono<ModelCallInput> prepareRequest(
                ModelCallInput input, String callId, ModelRequestPreparer.Purpose purpose) {
            return modelRequestPreparer == null
                    ? Mono.just(input)
                    : Mono.defer(
                                    () ->
                                            modelRequestPreparer.prepareObserved(
                                                    ReActAgent.this,
                                                    rc,
                                                    input,
                                                    callId,
                                                    purpose,
                                                    finalAnswerGateEngine::publishEvent))
                            .switchIfEmpty(
                                    Mono.error(
                                            new IllegalStateException(
                                                    "Model request preparer returned no request")));
        }

        private AgentEvent modelCallStart(String replyId) {
            finalAnswerGateEngine.recordReplyId(replyId);
            if (rc == null) return new ModelCallStartEvent(replyId);
            String key = ModelRequestPreparer.MANIFEST_ATTRIBUTE_PREFIX + replyId;
            Object manifest = rc.get(key);
            rc.put(key, null);
            ModelCallStartEvent event = new ModelCallStartEvent(replyId);
            return manifest == null ? event : event.withMetadataEntry("contextManifest", manifest);
        }

        private static String soToolReminderText() {
            return "<system-reminder>\n"
                    + "You MUST call the `"
                    + STRUCTURED_OUTPUT_TOOL_NAME
                    + "` tool to generate your final structured response. Do NOT output free-form"
                    + " text as the final answer.\n"
                    + "</system-reminder>";
        }

        /**
         * Appends the structured-output reminder to a request-local copy of the model input. The
         * reminder never enters {@code state.contextMutable()}, so hooks, middleware, session
         * persistence, and subsequent calls observe only the caller's real messages.
         * With final preparation enabled, keep the reminder separate so canonical history remains
         * unchanged for compaction's history comparison.
         */
        private ModelCallInput appendTransientSoToolReminder(ModelCallInput input) {
            if (soTool == null) {
                return input;
            }

            List<Msg> messages = new ArrayList<>(input.messages());
            TextBlock reminder = TextBlock.builder().text(soToolReminderText()).build();
            int lastIndex = messages.size() - 1;
            if (modelRequestPreparer == null
                    && lastIndex >= 0
                    && messages.get(lastIndex).getRole() == MsgRole.USER) {
                Msg last = messages.get(lastIndex);
                List<ContentBlock> content = new ArrayList<>(last.getContent());
                content.add(reminder);
                messages.set(lastIndex, last.withContent(List.copyOf(content)));
            } else {
                UserMessage.Builder reminderBuilder =
                        UserMessage.builder().name("user").content(List.of(reminder));
                if (modelRequestPreparer != null) {
                    reminderBuilder.metadata(
                            Map.of(
                                    Msg.METADATA_SYNTHETIC,
                                    true,
                                    Msg.METADATA_REMINDER_KIND,
                                    "structured_output"));
                }
                messages.add(reminderBuilder.build());
            }

            List<ToolSchema> tools = input.tools();
            boolean soToolPresent =
                    tools.stream()
                            .anyMatch(tool -> STRUCTURED_OUTPUT_TOOL_NAME.equals(tool.getName()));
            if (!soToolPresent) {
                tools = new ArrayList<>(tools);
                tools.add(
                        ToolSchema.builder()
                                .name(soTool.getName())
                                .description(soTool.getDescription())
                                .parameters(soTool.getParameters())
                                .strict(soTool.getStrict())
                                .outputSchema(soTool.getOutputSchema())
                                .build());
            }

            return new ModelCallInput(
                    List.copyOf(messages), List.copyOf(tools), input.options(), input.model());
        }

        /**
         * Appends the pending final-answer retry transcript to a request-local copy of the
         * model input, behind whatever the request ends with. The transcript is execution
         * state, not conversation: like the structured-output reminder, it reaches the model on
         * every request while the retry is unresolved and never enters {@code
         * state.contextMutable()}. It is synthetic, so a context builder treats it as a
         * request projection rather than conversation, and it is appended here — the innermost
         * model call — so no {@code ON_REASONING} middleware ever sees it.
         *
         * @param input the model call input
         * @return the input carrying the transcript, or {@code input} when none is pending
         */
        private ModelCallInput appendPendingRetry(ModelCallInput input) {
            List<Msg> transcript = state.getFinalAnswerRetry();
            if (transcript == null || transcript.isEmpty()) {
                return input;
            }
            List<Msg> messages = new ArrayList<>(input.messages());
            messages.addAll(transcript);
            return new ModelCallInput(
                    List.copyOf(messages), input.tools(), input.options(), input.model());
        }

        private Flux<AgentEvent> preparedModelCallStream(
                ReasoningContext context,
                ModelCallInput mci,
                boolean withToolEvents,
                String replyId) {

            if (withToolEvents) {
                toolsAllowedInRound =
                        mci.tools() != null
                                && !mci.tools().isEmpty()
                                && !(mci.options() != null
                                        && mci.options().getToolChoice()
                                                instanceof ToolChoice.None);
            }

            ModelCallBlockLifecycle blockLifecycle = new ModelCallBlockLifecycle(replyId);

            Flux<AgentEvent> modelEvents =
                    Flux.defer(
                                    () ->
                                            RecordedModels.wrap(mci.model(), rc, "REASONING")
                                                    .stream(
                                                            mci.messages(),
                                                            mci.tools(),
                                                            mci.options()))
                            .doOnError(this::recordNativeFailure)
                            .transform(this::untilInterrupted)
                            .concatMap(
                                    chunk ->
                                            Flux.deferContextual(
                                                    parentCtx -> {
                                                        List<Msg> chunkMsgs =
                                                                context.processChunk(chunk);
                                                        if (hookDispatcher.hasHooks()) {
                                                            for (Msg msg : chunkMsgs) {
                                                                hookDispatcher
                                                                        .fireReasoningChunk(
                                                                                msg,
                                                                                context,
                                                                                mci.model()
                                                                                        .getModelName())
                                                                        .contextWrite(
                                                                                ctx ->
                                                                                        ctx.putAll(
                                                                                                parentCtx))
                                                                        .subscribe();
                                                            }
                                                        }

                                                        List<AgentEvent> events = new ArrayList<>();
                                                        for (Msg msg : chunkMsgs) {
                                                            for (ContentBlock block :
                                                                    msg.getContent()) {
                                                                emitBlockEvents(
                                                                        block,
                                                                        context,
                                                                        blockLifecycle,
                                                                        withToolEvents,
                                                                        events);
                                                            }
                                                        }
                                                        return Flux.fromIterable(events);
                                                    }));

            Flux<AgentEvent> endEvents =
                    Flux.defer(
                            () -> {
                                List<AgentEvent> events = new ArrayList<>();
                                blockLifecycle.flushAll(events);
                                events.add(new ModelCallEndEvent(replyId, context.getChatUsage()));
                                return Flux.fromIterable(events);
                            });

            return Flux.concat(Flux.just(modelCallStart(replyId)), modelEvents, endEvents);
        }

        private void emitBlockEvents(
                ContentBlock block,
                ReasoningContext context,
                ModelCallBlockLifecycle blockLifecycle,
                boolean withToolEvents,
                List<AgentEvent> events) {

            if (block instanceof TextBlock tb) {
                blockLifecycle.startText(events);
                if (tb.getText() != null && !tb.getText().isEmpty()) {
                    events.add(
                            new TextBlockDeltaEvent(
                                    blockLifecycle.replyId,
                                    blockLifecycle.currentTextBlockId(),
                                    tb.getText()));
                }
            } else if (block instanceof ThinkingBlock tb) {
                blockLifecycle.startThinking(events);
                if (tb.getThinking() != null && !tb.getThinking().isEmpty()) {
                    events.add(
                            new ThinkingBlockDeltaEvent(
                                    blockLifecycle.replyId,
                                    blockLifecycle.currentThinkingBlockId(),
                                    tb.getThinking()));
                }
            } else if (withToolEvents && block instanceof ToolUseBlock tub) {
                String toolId = resolveToolCallId(tub, context);
                ToolUseBlock accumulated = context.getAccumulatedToolCall(toolId);
                String toolName = accumulated != null ? accumulated.getName() : tub.getName();
                blockLifecycle.startToolCall(toolId, toolName, events);
                if (tub.getContent() != null && !tub.getContent().isEmpty()) {
                    events.add(
                            new ToolCallDeltaEvent(
                                    blockLifecycle.replyId,
                                    toolId != null ? toolId : "",
                                    toolName,
                                    tub.getContent()));
                }
            } else if (withToolEvents
                    && block instanceof ToolResultBlock trb
                    && trb.isServerTool()) {
                blockLifecycle.flushServerToolCall(trb.getId(), events);
                events.addAll(serverToolResultEvents(trb, blockLifecycle.replyId));
            }
        }

        /**
         * Builds the complete tool-result lifecycle for a provider-executed tool result.
         *
         * <p>Only the server-tool marker is attached to events; the provider-specific raw result
         * remains on the final message and is not duplicated into the event stream.
         */
        private List<AgentEvent> serverToolResultEvents(ToolResultBlock result, String replyId) {
            String toolId = result.getId();
            String toolName = result.getName();
            Map<String, Object> eventMetadata = Map.of(ToolResultBlock.METADATA_SERVER_TOOL, true);

            List<AgentEvent> events = new ArrayList<>();
            events.add(
                    new ToolResultStartEvent(replyId, toolId, toolName)
                            .withMetadata(eventMetadata));

            for (ContentBlock block : result.getOutput()) {
                if (block instanceof TextBlock tb) {
                    events.add(
                            new ToolResultTextDeltaEvent(replyId, toolId, toolName, tb.getText())
                                    .withMetadata(eventMetadata));
                } else {
                    events.add(
                            new ToolResultDataDeltaEvent(replyId, toolId, toolName, block)
                                    .withMetadata(eventMetadata));
                }
            }

            events.add(
                    new ToolResultEndEvent(replyId, toolId, toolName, result.completedState())
                            .withMetadata(eventMetadata));

            return events;
        }

        /**
         * Tracks block lifecycle within one model-call subscription.
         *
         * <p>The model stream is consumed through {@code concatMap}, but the state holders keep the
         * previous thread-safe shape because model providers may deliver chunk content
         * unpredictably. Each contiguous text or thinking segment receives its own block ID so its
         * start, delta, and end events can be correlated independently.
         */
        private final class ModelCallBlockLifecycle {
            private final String replyId;
            private final AtomicBoolean textStarted = new AtomicBoolean(false);
            private final AtomicLong textSegmentSequence = new AtomicLong(0);
            private final AtomicReference<String> currentTextBlockId = new AtomicReference<>();
            private final AtomicBoolean thinkingStarted = new AtomicBoolean(false);
            private final AtomicLong thinkingSegmentSequence = new AtomicLong(0);
            private final AtomicReference<String> currentThinkingBlockId = new AtomicReference<>();
            private final Map<String, String> startedToolCalls = new ConcurrentHashMap<>();

            private ModelCallBlockLifecycle(String replyId) {
                this.replyId = replyId;
            }

            private void startText(List<AgentEvent> events) {
                flushThinking(events);
                if (textStarted.compareAndSet(false, true)) {
                    long segment = textSegmentSequence.incrementAndGet();
                    String blockId = segment == 1 ? "text" : "text-" + segment;
                    currentTextBlockId.set(blockId);
                    events.add(new TextBlockStartEvent(replyId, blockId));
                }
            }

            private String currentTextBlockId() {
                return currentTextBlockId.get();
            }

            private void startThinking(List<AgentEvent> events) {
                if (thinkingStarted.compareAndSet(false, true)) {
                    long segment = thinkingSegmentSequence.incrementAndGet();
                    String blockId = segment == 1 ? "thinking" : "thinking-" + segment;
                    currentThinkingBlockId.set(blockId);
                    events.add(new ThinkingBlockStartEvent(replyId, blockId));
                }
            }

            private String currentThinkingBlockId() {
                return currentThinkingBlockId.get();
            }

            private void startToolCall(String toolId, String toolName, List<AgentEvent> events) {
                if (toolId == null || startedToolCalls.containsKey(toolId)) {
                    return;
                }
                flushText(events);
                flushThinking(events);
                flushAllToolCalls(events);
                boolean visibleTool = toolName != null && !toolName.startsWith("__");
                if (visibleTool && startedToolCalls.putIfAbsent(toolId, toolName) == null) {
                    events.add(new ToolCallStartEvent(replyId, toolId, toolName));
                }
            }

            private void flushServerToolCall(String toolId, List<AgentEvent> events) {
                String toolName = startedToolCalls.remove(toolId);
                if (toolName != null) {
                    events.add(new ToolCallEndEvent(replyId, toolId, toolName));
                }
            }

            private void flushText(List<AgentEvent> events) {
                if (textStarted.compareAndSet(true, false)) {
                    String blockId = currentTextBlockId.getAndSet(null);
                    events.add(new TextBlockEndEvent(replyId, blockId));
                }
            }

            private void flushThinking(List<AgentEvent> events) {
                if (thinkingStarted.compareAndSet(true, false)) {
                    String blockId = currentThinkingBlockId.getAndSet(null);
                    events.add(new ThinkingBlockEndEvent(replyId, blockId));
                }
            }

            private void flushAllToolCalls(List<AgentEvent> events) {
                for (Map.Entry<String, String> tc : startedToolCalls.entrySet()) {
                    events.add(new ToolCallEndEvent(replyId, tc.getKey(), tc.getValue()));
                }
                startedToolCalls.clear();
            }

            private void flushAll(List<AgentEvent> events) {
                flushText(events);
                flushThinking(events);
                flushAllToolCalls(events);
            }
        }

        private String resolveToolCallId(ToolUseBlock tub, ReasoningContext context) {
            if (tub.getId() != null && !tub.getId().isEmpty()) {
                return tub.getId();
            }
            ToolUseBlock accumulated = context.getAccumulatedToolCall(null);
            return accumulated != null ? accumulated.getId() : null;
        }

        /**
         * Execute the acting phase.
         *
         * <p>This method executes only pending tools (those without results in context),
         * notifies hooks for successful tool results, and decides whether to continue iteration
         * or return (HITL stop, suspended tools, or structured output).
         *
         * <p>For tools that throw {@link io.agentscope.core.tool.ToolSuspendException}:
         * <ul>
         *   <li>The exception is caught by Toolkit and converted to a pending ToolResultBlock</li>
         *   <li>Successful results are stored in context, pending results are not</li>
         *   <li>Returns Msg with {@link GenerateReason#TOOL_SUSPENDED} containing suspended ToolUseBlocks</li>
         * </ul>
         *
         * @param iter Current iteration number
         * @return Mono containing the next phase or terminal result
         */
        private Mono<LoopState> acting(int iter) {
            return hostBoundary(rc, state, AgentExecutionHost.Boundary.ACTING)
                    .then(Mono.defer(() -> actingAtBoundary(iter)));
        }

        private Mono<LoopState> actingAtBoundary(int iter) {
            InvocationRecorder recorder = InvocationRecorder.from(rc);
            if (recorder != null) recorder.actingStep();
            List<ToolUseBlock> pendingToolCalls =
                    MessageUtils.extractPendingToolCalls(state.contextMutable(), getName());
            String replyId = UUID.randomUUID().toString().replace("-", "");

            // Tool calls whose streamed arguments never formed a valid JSON object (typically
            // truncated by a max-tokens stop) are not executable. Synthesize ERROR results with
            // the original call IDs so tool_use ↔ tool_result pairing stays complete, and never
            // hand them to the permission gate, middleware chain or executor. The loop continues
            // to the next reasoning iteration; no automatic retry is attempted this turn.
            List<ToolUseBlock> malformedToolCalls =
                    pendingToolCalls.stream().filter(ToolUseBlock::hasMalformedArguments).toList();
            if (!malformedToolCalls.isEmpty()) {
                writeMalformedArgumentResults(
                        malformedToolCalls,
                        replyId,
                        MessageUtils.lastAssistantReachedOutputLimit(
                                state.contextMutable(), getName()));
            }
            List<ToolUseBlock> executableToolCalls =
                    pendingToolCalls.stream().filter(tc -> !tc.hasMalformedArguments()).toList();

            List<ToolUseBlock> roundToolCalls = extractRecentToolCalls();

            if (executableToolCalls.isEmpty()) {
                if (!roundToolCalls.isEmpty()
                        && MessageUtils.allToolCallsDenied(
                                state.contextMutable(), roundToolCalls)) {
                    return emitAllToolsDeniedThroughMiddleware(roundToolCalls, iter);
                }
                return Mono.just(new ReasoningStep(iter + 1, false));
            }

            AtomicReference<List<Map.Entry<ToolUseBlock, ToolResultBlock>>> resultHolder =
                    new AtomicReference<>(List.of());

            // An interrupt can arrive in the result callback, before acting has written
            // the batch to the conversation. Ordinary calls need these results too.
            currentBatch = resultHolder;
            AtomicReference<RequestStopEvent> actingStopRequested = new AtomicReference<>();
            return hookDispatcher
                    .firePreActing(executableToolCalls, toolkit)
                    .flatMap(
                            toolCalls -> {
                                Function<ActingInput, Flux<AgentEvent>> actingCore =
                                        ai ->
                                                Flux.defer(
                                                        () ->
                                                                actingStream(
                                                                        ai.toolCalls(),
                                                                        replyId,
                                                                        resultHolder));
                                Flux<AgentEvent> stream =
                                        MiddlewareChain.build(
                                                        middlewaresAt(
                                                                MiddlewareBase.ExtensionPoint
                                                                        .ON_ACTING),
                                                        ReActAgent.this,
                                                        rc,
                                                        MiddlewareBase::onActing,
                                                        actingCore)
                                                .apply(new ActingInput(toolCalls));
                                return stream.doOnNext(
                                                ev -> {
                                                    if (ev instanceof RequestStopEvent rs) {
                                                        actingStopRequested.compareAndSet(null, rs);
                                                    }
                                                })
                                        .then(checkInterrupted())
                                        .onErrorResume(
                                                InterruptedException.class,
                                                error ->
                                                        finishInterruptedBatch(
                                                                resultHolder.get(), error))
                                        .then(Mono.fromSupplier(resultHolder::get));
                            })
                    .flatMap(
                            results -> {
                                // A stop must not discard results or repeat executed side effects.
                                // Persist completed results before returning; suspended calls stay
                                // pending and partial progress is never converted into success.
                                RequestStopEvent rs = actingStopRequested.get();
                                if (rs != null) {
                                    Map<String, Integer> callOrder = new HashMap<>();
                                    for (int i = 0; i < pendingToolCalls.size(); i++) {
                                        callOrder.put(pendingToolCalls.get(i).getId(), i);
                                    }
                                    List<Map.Entry<ToolUseBlock, ToolResultBlock>> orderedResults =
                                            results.stream()
                                                    .sorted(
                                                            Comparator.comparingInt(
                                                                    e ->
                                                                            callOrder.getOrDefault(
                                                                                    e.getKey()
                                                                                            .getId(),
                                                                                    Integer
                                                                                            .MAX_VALUE)))
                                                    .toList();
                                    return Flux.fromIterable(orderedResults)
                                            .filter(e -> !e.getValue().isSuspended())
                                            .concatMap(e -> notifyPostActingHook(e, false))
                                            .collectList()
                                            .map(
                                                    events ->
                                                            buildStopMsg(
                                                                    orderedResults,
                                                                    events,
                                                                    rs.getGenerateReason()))
                                            .map(LoopDone::new);
                                }
                                List<Map.Entry<ToolUseBlock, ToolResultBlock>> successPairs =
                                        results.stream()
                                                .filter(e -> !e.getValue().isSuspended())
                                                .toList();
                                List<Map.Entry<ToolUseBlock, ToolResultBlock>> pendingPairs =
                                        results.stream()
                                                .filter(e -> e.getValue().isSuspended())
                                                .toList();

                                if (successPairs.isEmpty()) {
                                    if (!pendingPairs.isEmpty()) {
                                        return Mono.just(
                                                new LoopDone(buildSuspendedMsg(pendingPairs)));
                                    }
                                    return Mono.just(new ReasoningStep(iter + 1, false));
                                }

                                boolean returnDirect =
                                        executableToolCalls.size() == roundToolCalls.size()
                                                && pendingPairs.isEmpty()
                                                && !successPairs.isEmpty()
                                                && successPairs.stream()
                                                        .allMatch(this::isReturnDirectToolCall);

                                // Fire the hook and persist every executed tool's result, then
                                // let the earliest stopAgent() win: takeUntil would cancel the
                                // tail's hooks and tool_result writes, leaving dangling
                                // tool_use for tools that already ran (cf.
                                // synthesizeErrorResultsForPendingToolCalls on the interrupt
                                // path). Past a stop, results persist verbatim — the turn ends
                                // via ACTING_STOP_REQUESTED, not the returnDirect short-circuit.
                                AtomicBoolean stopSeen = new AtomicBoolean();
                                return Flux.fromIterable(successPairs)
                                        .concatMap(
                                                e ->
                                                        notifyPostActingHook(
                                                                e, returnDirect && !stopSeen.get()))
                                        .doOnNext(
                                                e -> {
                                                    if (e.isStopRequested()) {
                                                        stopSeen.set(true);
                                                    }
                                                })
                                        .collectList()
                                        .map(this::earliestStopOrLast)
                                        .flatMap(
                                                event -> {
                                                    if (event.isStopRequested()) {
                                                        return Mono.just(
                                                                new LoopDone(
                                                                        event.getToolResultMsg()
                                                                                .withGenerateReason(
                                                                                        GenerateReason
                                                                                                .ACTING_STOP_REQUESTED)));
                                                    }

                                                    if (returnDirect) {
                                                        return finalizeReturnDirect(
                                                                        iter, successPairs, replyId)
                                                                .map(LoopDone::new);
                                                    }

                                                    if (!pendingPairs.isEmpty()) {
                                                        return Mono.just(
                                                                new LoopDone(
                                                                        buildSuspendedMsg(
                                                                                pendingPairs)));
                                                    }

                                                    return Mono.just(
                                                            new ReasoningStep(iter + 1, false));
                                                });
                            });
        }

        // Before interrupt reconciliation, process completed calls exactly once through the
        // host and hooks. Leave suspended and unstarted calls for the interruption handler.
        private Mono<Void> finishInterruptedBatch(
                List<Map.Entry<ToolUseBlock, ToolResultBlock>> results,
                InterruptedException error) {
            return Flux.fromIterable(results)
                    .filter(
                            e ->
                                    !e.getValue().isSuspended()
                                            && e.getValue().getState()
                                                    != ToolResultState.INTERRUPTED)
                    .concatMap(e -> notifyPostActingHook(e, isReturnDirectDeclaration(e.getKey())))
                    .then(Mono.error(error));
        }

        /**
         * Stream fine-grained {@link AgentEvent}s from tool execution during the acting phase.
         *
         * <p>Emits: {@link ToolResultStartEvent} → delta events → {@link ToolResultEndEvent}
         * for each tool call. The provided {@code resultHolder} is populated with the execution
         * results so the caller can process them afterward.
         *
         * @param toolCalls    the tool calls to execute
         * @param replyId      the reply identifier for event correlation
         * @param resultHolder populated with tool execution results on completion
         * @return event stream from tool execution
         */
        Flux<AgentEvent> actingStream(
                List<ToolUseBlock> toolCalls,
                String replyId,
                AtomicReference<List<Map.Entry<ToolUseBlock, ToolResultBlock>>> resultHolder) {

            // Middleware may have waited since the last interrupt check.
            throwIfInterrupted();
            // Grant gate ordered before the permission pipeline: an ungranted backend call
            // must not reach human confirmation — to the model it does not exist. Such calls
            // are resolved here with the executor gate's byte-identical not-found wording;
            // external (request-config) tools are caller-controlled and skip this gate.
            GrantPartition batch = partitionByGrant(toolCalls);
            List<ToolUseBlock> granted = batch.granted();
            List<Map.Entry<ToolUseBlock, ToolResultBlock>> ungranted = batch.ungranted();
            for (var entry : ungranted) {
                resolveAutomaticConfirmation(entry.getKey(), false);
            }
            if (granted.isEmpty()) {
                // Every call ungranted: resolve the whole batch without the permission
                // pipeline (no confirmation can be requested for non-existent tools).
                resultHolder.set(ungranted);
                return ungrantedEvents(ungranted, replyId)
                        .doOnNext(finalAnswerGateEngine::publishEvent);
            }

            var host = rc.get(AgentExecutionHost.class);
            Mono<AgentExecutionHost.ToolPlan> plan =
                    host == null
                            ? Mono.just(
                                    new AgentExecutionHost.ToolPlan(granted, Set.of(), Set.of()))
                            : host.prepareTools(rc, state, granted);
            return plan.flatMapMany(value -> gateToolPlan(value, replyId, resultHolder, ungranted))
                    .concatMap(
                            event -> {
                                if (event instanceof RequireUserConfirmEvent) {
                                    // Commit both the ASKING state/reply identity and the native
                                    // interaction request before subscribers can see the prompt.
                                    // Keep the SOP prompt for recovery if the first save fails.
                                    recordEvent(event);
                                    if (replyAccepted != null) {
                                        pendingPrompt = event;
                                        return saveStateToSession(this).thenReturn(event);
                                    }
                                    return saveStateToSession(this)
                                            .thenReturn(event)
                                            .doOnNext(this::publishPrompt);
                                }
                                if (event instanceof RequireExternalExecutionEvent
                                        && replyAccepted != null) {
                                    recordEvent(event);
                                    pendingPrompt = event;
                                    return Mono.just(event);
                                }
                                // Through the gate's guard like the reasoning events: it lets
                                // everything but the structured-output tool's lifecycle pass.
                                finalAnswerGateEngine.publishEvent(event);
                                return Mono.just(event);
                            });
        }

        private Flux<AgentEvent> gateToolPlan(
                AgentExecutionHost.ToolPlan plan,
                String replyId,
                AtomicReference<List<Map.Entry<ToolUseBlock, ToolResultBlock>>> resultHolder,
                List<Map.Entry<ToolUseBlock, ToolResultBlock>> ungranted) {
            List<ToolUseBlock> granted = plan.calls();
            return evaluatePermissions(plan)
                    .flatMapMany(
                            gate -> {
                                // Both the host and permission checks can wait asynchronously.
                                if (interruption.isInterrupted()) {
                                    return Flux.error(
                                            new InterruptedException(
                                                    "Agent execution interrupted"));
                                }
                                List<ToolUseBlock> pending = gate.pendingAsk();
                                Set<String> autoDenied = gate.autoDeniedIds();

                                // Mark ToolUseBlock.state in context for every gated tool. ALLOWED
                                // calls run immediately; ASKING calls cause the agent to pause and
                                // return; DENIED calls get DENIED ToolResultBlocks written below.
                                // Ungranted calls were already resolved above and need no state
                                // update (same rationale as DENIED).
                                Map<String, ToolCallState> stateUpdates = new HashMap<>();
                                for (ToolUseBlock tc : granted) {
                                    String id = tc.getId();
                                    boolean denied = autoDenied.contains(id);
                                    boolean asking =
                                            pending.stream().anyMatch(p -> p.getId().equals(id));
                                    if (!asking) resolveAutomaticConfirmation(tc, !denied);
                                    if (!denied) {
                                        stateUpdates.put(
                                                id,
                                                asking
                                                        ? ToolCallState.ASKING
                                                        : ToolCallState.ALLOWED);
                                    }
                                }
                                updateToolCallStates(stateUpdates);

                                if (pending.isEmpty()) {
                                    return runToolBatch(
                                            granted, autoDenied, replyId, resultHolder, ungranted);
                                }

                                // Permission HITL: surface the pending tool calls, persist any
                                // auto-denied results so the second call can identify which ones
                                // still need confirmation, then signal stop via RequestStopEvent.
                                // The agent's acting() will see the RequestStopEvent, set the
                                // GenerateReason to PERMISSION_ASKING, and return.
                                if (!autoDenied.isEmpty()) {
                                    // Write DENIED results in-place so they aren't re-evaluated on
                                    // resume.
                                    writeAutoDeniedResults(granted, autoDenied);
                                }
                                if (!ungranted.isEmpty()) {
                                    // Same in-place stance as auto-denied results: ungranted
                                    // calls are resolved now so resume does not see them pending.
                                    writeUngrantedResults(ungranted);
                                }
                                // resultHolder may be inspected by the caller after stream
                                // completion;
                                // initialise it to empty since no successful execution happened.
                                resultHolder.set(List.of());
                                persistPendingRequestReplyId(
                                        Msg.METADATA_CONFIRM_REQUEST_REPLY_ID, replyId);
                                Flux<AgentEvent> autoDeniedEvents =
                                        ungrantedEvents(ungranted, replyId)
                                                .concatWith(
                                                        Flux.fromIterable(granted)
                                                                .filter(
                                                                        tc ->
                                                                                autoDenied.contains(
                                                                                        tc.getId()))
                                                                .concatMapIterable(
                                                                        tc ->
                                                                                deniedToolResultEvents(
                                                                                        tc,
                                                                                        replyId,
                                                                                        PERMISSION_DENIED_BY_RULES)));
                                return autoDeniedEvents.concatWith(
                                        Flux.just(
                                                new RequireUserConfirmEvent(replyId, pending),
                                                new RequestStopEvent(
                                                        "permission asking",
                                                        GenerateReason.PERMISSION_ASKING)));
                            });
        }

        // A rule remembered with a partial reply can settle a sibling call without another
        // user decision. Close only its prior interaction, never synthesize a user reply.
        private void resolveAutomaticConfirmation(ToolUseBlock call, boolean allowed) {
            if (call.getState() != ToolCallState.ASKING) return;
            var recorder = InvocationRecorder.from(rc);
            if (recorder == null) return;
            recorder.append(
                    "interaction/resolved",
                    Map.of(
                            "requestId",
                            call.getId(),
                            "kind",
                            "confirmation",
                            "status",
                            allowed ? "allowed" : "denied"));
            if (!unanswered.isEmpty()) unanswered.remove(call.getId());
        }

        /**
         * Synthesise DENIED ToolResultBlocks for tools that were rejected by deny rules and append
         * them to context so the conversation reflects the rejection (and resume doesn't see them
         * as pending).
         */
        private void writeAutoDeniedResults(List<ToolUseBlock> toolCalls, Set<String> deniedIds) {
            for (ToolUseBlock tc : toolCalls) {
                if (!deniedIds.contains(tc.getId())) {
                    continue;
                }
                ToolResultBlock denied =
                        ToolResultBlock.text(PERMISSION_DENIED_BY_RULES)
                                .withIdAndName(tc.getId(), tc.getName())
                                .withState(ToolResultState.DENIED);
                Msg deniedMsg = ToolResultMessageBuilder.buildToolResultMsg(denied, tc, getName());
                state.contextMutable().add(deniedMsg);
            }
        }

        /**
         * Synthesise ERROR ToolResultBlocks for tool calls whose streamed arguments never formed a
         * valid JSON object (marked via {@link
         * ToolUseBlock#METADATA_MALFORMED_ARGUMENTS}). The handler is never invoked; results are
         * appended to the context and emitted as lifecycle events so the tool_use ↔ tool_result
         * pairing stays complete and the model can reissue the call.
         */
        private void writeMalformedArgumentResults(
                List<ToolUseBlock> toolCalls, String replyId, boolean outputLimitReached) {
            String message =
                    outputLimitReached ? OUTPUT_LIMIT_TOOL_ARGUMENTS : INVALID_TOOL_ARGUMENTS;
            for (ToolUseBlock tc : toolCalls) {
                ToolResultBlock errorResult =
                        ToolResultBlock.error(tc.getId(), message)
                                .withMetadata(
                                        ToolErrorMetadata.of(
                                                ToolErrorKind.INVALID_ARGUMENT, tc.getName()));
                Msg toolResultMsg =
                        ToolResultMessageBuilder.buildToolResultMsg(errorResult, tc, getName());
                state.contextMutable().add(toolResultMsg);
                finalAnswerGateEngine.publishEvent(
                        new ToolResultStartEvent(replyId, tc.getId(), tc.getName()));
                finalAnswerGateEngine.publishEvent(
                        new ToolResultTextDeltaEvent(replyId, tc.getId(), tc.getName(), message));
                finalAnswerGateEngine.publishEvent(
                        new ToolResultEndEvent(
                                        replyId, tc.getId(), tc.getName(), ToolResultState.ERROR)
                                .withMetadata(errorResult.getMetadata()));
            }
        }

        /**
         * Execute the given tool calls, synthesising DENIED results for any tool whose id is in
         * {@code deniedIds} (skipping toolkit invocation for those) and running the rest through
         * {@link #executeToolCalls(List)}. The combined results — including the {@code ungranted}
         * entries resolved before the permission pipeline — are written to {@code resultHolder}
         * and emitted as a stream of fine-grained {@link AgentEvent}s.
         */
        private Flux<AgentEvent> runToolBatch(
                List<ToolUseBlock> toolCalls,
                Set<String> deniedIds,
                String replyId,
                AtomicReference<List<Map.Entry<ToolUseBlock, ToolResultBlock>>> resultHolder,
                List<Map.Entry<ToolUseBlock, ToolResultBlock>> ungranted) {

            List<Map.Entry<ToolUseBlock, ToolResultBlock>> deniedEntries = new ArrayList<>();
            List<ToolUseBlock> approved = new ArrayList<>();
            for (ToolUseBlock tc : toolCalls) {
                if (deniedIds.contains(tc.getId())) {
                    ToolResultBlock denied =
                            ToolResultBlock.text(PERMISSION_DENIED_BY_RULES)
                                    .withIdAndName(tc.getId(), tc.getName())
                                    .withState(ToolResultState.DENIED);
                    deniedEntries.add(Map.entry(tc, denied));
                } else {
                    approved.add(tc);
                }
            }

            // Certified delivery: a batch whose every executable call targets a
            // returnDirect-declared tool can short-circuit into the final answer, so its
            // tool outputs are candidate content — withhold the content events while a
            // gate is active (lifecycle events still stream; the accept landing projects
            // the certified text after the verdict). Decided by declaration upfront:
            // success is known only after execution, and a returnDirect batch that
            // fails and feeds the model simply does so without streamed content (the
            // result itself still reaches the model, memory, and the journal audit).
            boolean withholdCandidateContent =
                    finalAnswerGateEngine.active()
                            && ungranted.isEmpty()
                            && deniedIds.isEmpty()
                            && approved.stream().allMatch(this::isReturnDirectDeclaration);

            Flux<AgentEvent> deniedEvents =
                    ungrantedEvents(ungranted, replyId)
                            .concatWith(
                                    Flux.fromIterable(deniedEntries)
                                            .concatMap(
                                                    entry -> {
                                                        ToolUseBlock use = entry.getKey();
                                                        ToolCallParam deniedParam =
                                                                ToolCallParam.builder()
                                                                        .toolUseBlock(use)
                                                                        .agent(ReActAgent.this)
                                                                        .runtimeContext(
                                                                                buildMergedRuntimeContext(
                                                                                        rc))
                                                                        .build();
                                                        return ActionObservations.observe(
                                                                        deniedParam,
                                                                        () ->
                                                                                Mono.just(
                                                                                        entry
                                                                                                .getValue()))
                                                                .thenMany(
                                                                        Flux.fromIterable(
                                                                                deniedToolResultEvents(
                                                                                        use,
                                                                                        replyId,
                                                                                        PERMISSION_DENIED_BY_RULES)));
                                                    }));

            resultHolder.set(combineResolvedResults(ungranted, deniedEntries, List.of()));
            if (approved.isEmpty()) {
                return deniedEvents;
            }

            // Capture the parent Reactor Context (set by AgentBase.createEventStream, which puts
            // the
            // SubagentEventBus there) so we can forward it into the inner executeToolCalls
            // subscribe.
            // Without this, the bare .subscribe() below detaches from the upstream chain and tools
            // like AgentSpawnTool see an empty ContextView, breaking child-event forwarding.
            Flux<AgentEvent> approvedEvents =
                    Flux.<AgentEvent>deferContextual(
                            parentCtx ->
                                    Flux.<AgentEvent>create(
                                            sink -> {
                                                // Start/progress/result events now come from the
                                                // executor as it reaches each tool, so
                                                // ToolResultStartEvent reflects actual execution
                                                // start instead of batch admission.
                                                ToolResultCallback callback =
                                                        new ToolResultCallback(
                                                                replyId,
                                                                sink,
                                                                parentCtx,
                                                                resultHolder,
                                                                withholdCandidateContent);
                                                Disposable toolCallsDisposable =
                                                        executeToolCalls(approved, callback)
                                                                .contextWrite(
                                                                        ctx -> {
                                                                            Context merged =
                                                                                    ctx.putAll(
                                                                                            parentCtx);
                                                                            if (!merged.hasKey(
                                                                                            SubagentEventBus
                                                                                                    .CONTEXT_KEY)
                                                                                    && !merged
                                                                                            .hasKey(
                                                                                                    AgentEventEmitter
                                                                                                            .CONTEXT_KEY)) {
                                                                                if (eventSink
                                                                                        != null) {
                                                                                    merged =
                                                                                            merged
                                                                                                    .put(
                                                                                                            AgentEventEmitter
                                                                                                                    .CONTEXT_KEY,
                                                                                                            (AgentEventEmitter)
                                                                                                                    eventSink
                                                                                                                            ::next);
                                                                                } else if (externalEventEmitter
                                                                                        != null) {
                                                                                    merged =
                                                                                            merged
                                                                                                    .put(
                                                                                                            AgentEventEmitter
                                                                                                                    .CONTEXT_KEY,
                                                                                                            externalEventEmitter);
                                                                                }
                                                                            }
                                                                            return merged;
                                                                        })
                                                                .subscribe(
                                                                        results -> {
                                                                            resultHolder.set(
                                                                                    combineResolvedResults(
                                                                                            ungranted,
                                                                                            deniedEntries,
                                                                                            results));
                                                                            requestExternalTools(
                                                                                    results,
                                                                                    replyId, sink);
                                                                            sink.complete();
                                                                        },
                                                                        sink::error);
                                                sink.onCancel(toolCallsDisposable);
                                            }));

            return deniedEvents.concatWith(approvedEvents);
        }

        /**
         * Outcome of running every {@link ToolBase} call through the {@link PermissionEngine}.
         *
         * @param pendingAsk tool calls that require user confirmation before execution.
         * @param autoDeniedIds ids of tool calls whose decision was {@code DENY}; the agent loop
         *     synthesises denied results for them without invoking the tool.
         */
        private record PermissionGate(List<ToolUseBlock> pendingAsk, Set<String> autoDeniedIds) {}

        /**
         * Run every tool call through the permission gate.
         *
         * <p>When the agent's {@link io.agentscope.core.permission.PermissionContextState} is trivial
         * (default mode, no rules, no working directories — i.e. the user has not opted into the
         * permission system) we fall back to the lightweight pre-2.0 path: the tool's own
         * {@link ToolBase#checkPermissions} ASK gates a confirmation, anything else is approved.
         *
         * <p>Otherwise we engage the full {@link PermissionEngine} pipeline so deny/ask/allow rules
         * and EXPLORE/ACCEPT_EDITS/BYPASS/DONT_ASK modes are honoured before execution. Legacy
         * {@link AgentTool}s that do not extend {@link ToolBase} always pass through approved.
         */
        private Mono<PermissionGate> evaluatePermissions(AgentExecutionHost.ToolPlan plan) {
            var toolCalls = plan.calls();
            if (toolCalls == null || toolCalls.isEmpty()) {
                return Mono.just(new PermissionGate(List.of(), Set.of()));
            }
            // Ask the engine whenever the context it was actually built from is non-trivial, not
            // the persisted one: with the builder's rules authoritative the engine may carry rules
            // for a session whose persisted context is empty, and reading the session's context
            // here would leave that session on the lightweight path where no rule is consulted.
            boolean useEngine = !permissionEngine.getContext().isTrivial();
            return Flux.fromIterable(toolCalls)
                    .concatMap(
                            use -> {
                                if (plan.denied().contains(use.getId()))
                                    return Mono.just(
                                            new PermissionVerdict(use, PermissionBehavior.DENY));
                                return evaluateOne(use, useEngine)
                                        .map(
                                                verdict ->
                                                        plan.confirm().contains(use.getId())
                                                                        && use.getState()
                                                                                != ToolCallState
                                                                                        .ALLOWED
                                                                        && verdict.behavior()
                                                                                != PermissionBehavior
                                                                                        .DENY
                                                                ? new PermissionVerdict(
                                                                        use, PermissionBehavior.ASK)
                                                                : verdict);
                            })
                    .collectList()
                    .map(
                            verdicts -> {
                                List<ToolUseBlock> pending = new ArrayList<>();
                                Set<String> denied = new HashSet<>();
                                for (PermissionVerdict v : verdicts) {
                                    switch (v.behavior()) {
                                        case DENY -> denied.add(v.use().getId());
                                        case ASK -> pending.add(v.use());
                                        case ALLOW, PASSTHROUGH -> {
                                            // auto-approved; falls through to execution
                                        }
                                    }
                                }
                                return new PermissionGate(pending, denied);
                            });
        }

        private Mono<PermissionVerdict> evaluateOne(ToolUseBlock use, boolean useEngine) {
            // Tools already promoted to ALLOWED by user confirmation skip the engine entirely.
            if (use.getState() == ToolCallState.ALLOWED) {
                return Mono.just(new PermissionVerdict(use, PermissionBehavior.ALLOW));
            }
            AgentTool tool = activeToolkit.getTool(use.getName(), toolRequestConfig);
            if (!(tool instanceof ToolBase tb)) {
                return Mono.just(new PermissionVerdict(use, PermissionBehavior.ALLOW));
            }
            Map<String, Object> input = use.getInput() == null ? Map.of() : use.getInput();
            if (useEngine) {
                return permissionEngine
                        .checkPermission(tb, input)
                        .map(
                                decision ->
                                        new PermissionVerdict(
                                                use,
                                                decision == null
                                                        ? PermissionBehavior.ASK
                                                        : decision.getBehavior()));
            }
            return tb.checkPermissions(input, state.getPermissionContext())
                    .map(
                            decision -> {
                                if (decision == null) {
                                    return new PermissionVerdict(use, PermissionBehavior.ALLOW);
                                }
                                // In the legacy lightweight path only an explicit ASK from the tool
                                // gates execution; PASSTHROUGH and ALLOW both run, DENY is
                                // honoured.
                                return switch (decision.getBehavior()) {
                                    case ASK -> new PermissionVerdict(use, PermissionBehavior.ASK);
                                    case DENY ->
                                            new PermissionVerdict(use, PermissionBehavior.DENY);
                                    default -> new PermissionVerdict(use, PermissionBehavior.ALLOW);
                                };
                            });
        }

        private record PermissionVerdict(ToolUseBlock use, PermissionBehavior behavior) {}

        /**
         * Grant check for the acting phase, ordered before the permission pipeline so an
         * ungranted call never reaches human confirmation. Mirrors the executor gate ({@code
         * ToolExecutor.requireToolGranted}) — same not-found wording, same external-tool and
         * missing-surface bypasses; the executor gate stays as defense in depth.
         *
         * @param use the tool call to check
         * @return the denial wording, or {@code null} when the call proceeds
         */
        private String grantDenialFor(ToolUseBlock use) {
            // Same check as ToolExecutor's fromRequestConfig (overrides() is package-private
            // there): a name shadowed by an external tool is caller-controlled, never
            // grant-trimmed.
            if (toolRequestConfig.externalTools().containsKey(use.getName())) {
                return null;
            }
            CapabilitySurface surface = rc.get(CapabilitySurface.class);
            if (surface == null) {
                return null; // no surface on this path: unrestricted (trusted direct call)
            }
            AgentTool tool = activeToolkit.getTool(use.getName(), toolRequestConfig);
            if (tool == null) {
                return null; // unknown tool: the executor's not-found wording applies
            }
            if (surface.allowsTool(tool, activeToolkit.getToolGroupsOf(use.getName()))) {
                return null;
            }
            log.warn(
                    "Denied ungranted tool call (grant, pre-permission): tool='{}',"
                            + " userId='{}', sessionId='{}', agentId='{}'",
                    use.getName(),
                    rc.getUserId(),
                    rc.getSessionId(),
                    getAgentId());
            return "Tool not found: " + use.getName();
        }

        /** Pre-permission grant partition of one acting batch. */
        private record GrantPartition(
                List<ToolUseBlock> granted,
                List<Map.Entry<ToolUseBlock, ToolResultBlock>> ungranted) {}

        /**
         * Split an acting batch by the grant gate. Ungranted backend calls are paired with a
         * synthesized not-found result here; everything else proceeds to the permission
         * pipeline.
         */
        private GrantPartition partitionByGrant(List<ToolUseBlock> toolCalls) {
            List<ToolUseBlock> granted = new ArrayList<>(toolCalls.size());
            List<Map.Entry<ToolUseBlock, ToolResultBlock>> ungranted = new ArrayList<>();
            for (ToolUseBlock tc : toolCalls) {
                String denial = grantDenialFor(tc);
                if (denial != null) {
                    // Same text and metadata as the executor's not-found result.
                    ungranted.add(
                            Map.entry(
                                    tc,
                                    ToolResultBlock.error(denial)
                                            .withMetadata(
                                                    ToolErrorMetadata.of(
                                                            ToolErrorKind.NOT_FOUND, tc.getName()))
                                            .withIdAndName(tc.getId(), tc.getName())));
                } else {
                    granted.add(tc);
                }
            }
            return new GrantPartition(granted, ungranted);
        }

        /**
         * Event stream for ungranted calls, observed through {@link ActionObservations} exactly
         * like permission-denied calls so session recordings keep a complete action timeline
         * for every resolved tool call.
         */
        private Flux<AgentEvent> ungrantedEvents(
                List<Map.Entry<ToolUseBlock, ToolResultBlock>> entries, String replyId) {
            return Flux.fromIterable(entries)
                    .concatMap(
                            entry -> {
                                ToolUseBlock use = entry.getKey();
                                ToolCallParam ungrantedParam =
                                        ToolCallParam.builder()
                                                .toolUseBlock(use)
                                                .agent(ReActAgent.this)
                                                .runtimeContext(buildMergedRuntimeContext(rc))
                                                .build();
                                return ActionObservations.observe(
                                                ungrantedParam, () -> Mono.just(entry.getValue()))
                                        .thenMany(
                                                Flux.fromIterable(
                                                        ungrantedToolResultEvents(entry, replyId)));
                            });
        }

        /**
         * Build the synthesized ERROR tool-result lifecycle for an ungranted call. The delta
         * text is taken from the result block itself, so the event stream and the recorded
         * result can never drift apart.
         */
        private List<AgentEvent> ungrantedToolResultEvents(
                Map.Entry<ToolUseBlock, ToolResultBlock> entry, String replyId) {
            ToolUseBlock use = entry.getKey();
            String text = ((TextBlock) entry.getValue().getOutput().get(0)).getText();
            return List.of(
                    new ToolResultStartEvent(replyId, use.getId(), use.getName()),
                    new ToolResultTextDeltaEvent(replyId, use.getId(), use.getName(), text)
                            .withMetadata(entry.getValue().getMetadata()),
                    new ToolResultEndEvent(
                                    replyId, use.getId(), use.getName(), ToolResultState.ERROR)
                            .withMetadata(entry.getValue().getMetadata()));
        }

        /**
         * Append ungranted results to the conversation context so a permission pause does not
         * leave them pending on resume (the same in-place stance as {@code
         * writeAutoDeniedResults}).
         */
        private void writeUngrantedResults(List<Map.Entry<ToolUseBlock, ToolResultBlock>> entries) {
            for (Map.Entry<ToolUseBlock, ToolResultBlock> entry : entries) {
                Msg msg =
                        ToolResultMessageBuilder.buildToolResultMsg(
                                entry.getValue(), entry.getKey(), getName());
                state.contextMutable().add(msg);
            }
        }

        /**
         * Combine the resolved-before-execution results (ungranted, then permission-denied)
         * with the executed results, preserving the batch's resolution order.
         */
        private static List<Map.Entry<ToolUseBlock, ToolResultBlock>> combineResolvedResults(
                List<Map.Entry<ToolUseBlock, ToolResultBlock>> ungranted,
                List<Map.Entry<ToolUseBlock, ToolResultBlock>> deniedEntries,
                List<Map.Entry<ToolUseBlock, ToolResultBlock>> executed) {
            List<Map.Entry<ToolUseBlock, ToolResultBlock>> merged = new ArrayList<>(ungranted);
            merged.addAll(deniedEntries);
            merged.addAll(executed);
            return merged;
        }

        private void requestExternalTools(
                List<Map.Entry<ToolUseBlock, ToolResultBlock>> results,
                String replyId,
                FluxSink<AgentEvent> sink) {
            var calls =
                    results.stream()
                            .filter(entry -> entry.getValue().isSuspended())
                            .map(Map.Entry::getKey)
                            .toList();
            if (calls.isEmpty()) {
                if (results.stream()
                        .map(Map.Entry::getValue)
                        .anyMatch(ReActAgent::isExecutedToolResult)) {
                    actedInCall = true;
                    consecutiveIncompleteTaskContinuations = 0;
                }
                return;
            }
            if (sink.isCancelled()) return;
            var request = new RequireExternalExecutionEvent(replyId, calls);
            if (interruption.isInterrupted()) {
                endInterruptedExternalTools(request);
                return;
            }
            persistPendingRequestReplyId(Msg.METADATA_EXTERNAL_EXECUTION_REQUEST_REPLY_ID, replyId);
            sink.next(request);
        }

        // Suspended tools emitted a start, but no caller will provide the matching
        // result when the request is interrupted before delivery.
        private void endInterruptedExternalTools(RequireExternalExecutionEvent request) {
            for (var call : request.getToolCalls()) {
                finalAnswerGateEngine.publishEvent(
                        new ToolResultEndEvent(
                                request.getReplyId(),
                                call.getId(),
                                call.getName(),
                                ToolResultState.INTERRUPTED));
            }
        }

        /**
         * Publish start, progress, and result events for locally dispatched tool calls.
         *
         * <p>Tracks resolved results per call id: the batch error fallback re-processes every
         * call, but calls that already resolved must keep their real result and must not receive
         * a second round of events. The instance is created per batch inside {@code
         * Flux.create}, so this state never outlives one batch and the shared {@link Toolkit}
         * stays stateless.
         */
        private final class ToolResultCallback implements ToolExecutionCallback {
            private final String replyId;
            private final FluxSink<AgentEvent> sink;
            private final reactor.util.context.ContextView parentContext;
            private final AtomicReference<List<Map.Entry<ToolUseBlock, ToolResultBlock>>>
                    resultHolder;

            /**
             * Whether this batch's content events are withheld pre-verdict: the gate is
             * active and every executable call targets a returnDirect-declared tool, so the
             * outputs are final-answer candidates. Lifecycle events still stream; the
             * certified text projects after the verdict.
             */
            private final boolean withholdContent;

            /** Results resolved before batch settlement, by call id. */
            private final ConcurrentHashMap<String, ToolResultBlock> combineResolvedResults =
                    new ConcurrentHashMap<>();

            /** Ids of calls whose start has been published. */
            private final Set<String> startedCalls = ConcurrentHashMap.newKeySet();

            private ToolResultCallback(
                    String replyId,
                    FluxSink<AgentEvent> sink,
                    reactor.util.context.ContextView parentContext,
                    AtomicReference<List<Map.Entry<ToolUseBlock, ToolResultBlock>>> resultHolder,
                    boolean withholdContent) {
                this.replyId = replyId;
                this.sink = sink;
                this.parentContext = parentContext;
                this.resultHolder = resultHolder;
                this.withholdContent = withholdContent;
            }

            private void emit(AgentEvent event) {
                sink.next(event);
            }

            @Override
            public boolean isInterrupted() {
                return interruption.isInterrupted() || sink.isCancelled();
            }

            @Override
            public void onStart(ToolUseBlock call) {
                // Idempotent: the executor fires this once per invocation, and the batch error
                // fallback calls it defensively for calls that never reached the executor.
                if (isInterrupted() || !startedCalls.add(call.getId())) return;
                emit(new ToolResultStartEvent(replyId, call.getId(), call.getName()));
            }

            @Override
            public void onProgress(ToolUseBlock call, ToolResultBlock progress) {
                if (!withholdContent && progress.getOutput() != null) {
                    for (ContentBlock block : progress.getOutput()) {
                        emit(
                                new ToolProgressEvent(replyId, call.getId(), call.getName(), block)
                                        .withMetadata(progress.getMetadata()));
                    }
                }
                hookDispatcher
                        .fireActingChunk(call, progress, toolkit)
                        .contextWrite(ctx -> ctx.putAll(parentContext))
                        .subscribe();
            }

            @Override
            public void onResult(ToolUseBlock call, ToolResultBlock result) {
                // Record before the suspended check so an earlier suspension survives the batch
                // error fallback; only the first resolution publishes events.
                if (combineResolvedResults.putIfAbsent(call.getId(), result) != null) return;
                // Publish the completed fact before its events: middleware can end the acting
                // stream on a result event, before the batch's final collector has run.
                resultHolder.updateAndGet(
                        resolved -> {
                            List<Map.Entry<ToolUseBlock, ToolResultBlock>> snapshot =
                                    new ArrayList<>(resolved);
                            snapshot.add(Map.entry(call, result));
                            return List.copyOf(snapshot);
                        });
                // Calls still queued when the batch stopped never emitted a start.
                if (result.isSuspended() || !startedCalls.contains(call.getId())) return;
                Map<String, Object> metadata = result.getMetadata();
                if (!withholdContent && result.getOutput() != null) {
                    for (ContentBlock block : result.getOutput()) {
                        AgentEvent event =
                                block instanceof TextBlock text
                                        ? new ToolResultTextDeltaEvent(
                                                replyId,
                                                call.getId(),
                                                call.getName(),
                                                text.getText())
                                        : new ToolResultDataDeltaEvent(
                                                replyId, call.getId(), call.getName(), block);
                        emit(event.withMetadata(metadata));
                    }
                }
                emit(
                        new ToolResultEndEvent(
                                        replyId,
                                        call.getId(),
                                        call.getName(),
                                        result.completedState())
                                .withMetadata(metadata));
            }

            /** Result already resolved for {@code call}, or {@code null} if it never settled. */
            private ToolResultBlock resolvedResult(ToolUseBlock call) {
                return combineResolvedResults.get(call.getId());
            }
        }

        /**
         * Build a message containing suspended tool calls for user execution.
         *
         * <p>The message contains each suspended call's ToolUseBlock paired with a marker
         * ToolResultBlock (empty output, {@link ToolResultState#SUSPENDED}).
         *
         * @param pendingPairs List of (ToolUseBlock, pending ToolResultBlock) pairs
         * @return Msg with GenerateReason.TOOL_SUSPENDED
         */
        private Msg buildSuspendedMsg(List<Map.Entry<ToolUseBlock, ToolResultBlock>> pendingPairs) {
            List<ContentBlock> content = new ArrayList<>();
            for (Map.Entry<ToolUseBlock, ToolResultBlock> pair : pendingPairs) {
                content.add(pair.getKey());
                content.add(pair.getValue());
            }
            return AssistantMessage.builder()
                    .name(getName())
                    .content(content)
                    .generateReason(GenerateReason.TOOL_SUSPENDED)
                    .build();
        }

        /**
         * Build a stop-acknowledgement Msg for middleware-requested stops during acting. Preserves
         * any already-collected tool results so the caller sees partial progress.
         */
        private Msg buildStopMsg(
                List<Map.Entry<ToolUseBlock, ToolResultBlock>> results,
                List<PostActingEvent> completedEvents,
                GenerateReason reason) {
            if (reason == GenerateReason.PERMISSION_ASKING) {
                Msg lastAssistant = MessageUtils.lastAssistantMessage(state.contextMutable());
                if (lastAssistant != null) {
                    return lastAssistant.withGenerateReason(GenerateReason.PERMISSION_ASKING);
                }
            }
            List<ContentBlock> content = new ArrayList<>();
            int completedIndex = 0;
            for (Map.Entry<ToolUseBlock, ToolResultBlock> pair : results) {
                content.add(pair.getKey());
                if (pair.getValue().isSuspended()) {
                    content.add(pair.getValue());
                } else {
                    // Hooks ran in this same order. Use the message actually written to history:
                    // a message rewrite takes precedence over a block rewrite or the raw result.
                    content.addAll(
                            completedEvents.get(completedIndex++).getToolResultMsg().getContent());
                }
            }
            return AssistantMessage.builder()
                    .name(getName())
                    .content(content)
                    .generateReason(reason)
                    .build();
        }

        /**
         * Execute tool calls and return paired results.
         *
         * <p>If tool execution fails (timeout, error, etc.), this method generates error tool results
         * for all pending tool calls instead of propagating the error. This ensures the agent can
         * continue processing and the model receives proper error feedback. Calls that already
         * resolved keep their real result and are not re-notified; the generated error results
         * for the remaining calls are passed to the callback, and calls that never started
         * receive their start notification first.
         *
         * @param toolCalls The list of tool calls (potentially modified by PreActingEvent hooks)
         * @return Mono containing list of (ToolUseBlock, ToolResultBlock) pairs
         */
        private Mono<List<Map.Entry<ToolUseBlock, ToolResultBlock>>> executeToolCalls(
                List<ToolUseBlock> toolCalls, ToolResultCallback callback) {
            return checkInterrupted()
                    .then(Mono.defer(() -> dispatchToolCalls(toolCalls, callback)))
                    .map(
                            results ->
                                    IntStream.range(0, toolCalls.size())
                                            .mapToObj(
                                                    i ->
                                                            Map.entry(
                                                                    toolCalls.get(i),
                                                                    results.get(i)))
                                            .toList())
                    .onErrorResume(
                            Exception.class,
                            error -> {
                                // Preserve interruption signal for agent stop policy
                                if (ActionObservationException.causedBy(error)
                                        || JournalException.causedBy(error))
                                    return Mono.error(error);
                                if (Exceptions.unwrap(error)
                                        instanceof InterruptedException interrupted) {
                                    return Mono.error(interrupted);
                                }
                                // Generate error tool results for all pending tool calls.
                                // Only catch Exception subclasses; critical JVM errors
                                // (e.g. OutOfMemoryError) are left to propagate.
                                String errorMsg = ExceptionUtils.getErrorMessage(error);
                                log.error(
                                        "Tool execution failed, generating error results for {}"
                                                + " tool calls",
                                        toolCalls.size(),
                                        error);
                                List<Map.Entry<ToolUseBlock, ToolResultBlock>> errorResults =
                                        toolCalls.stream()
                                                .map(
                                                        toolCall -> {
                                                            // A call that already resolved keeps
                                                            // its real result: the event layer
                                                            // already published it, and telling
                                                            // the model a finished tool failed
                                                            // invites pointless retries.
                                                            ToolResultBlock resolved =
                                                                    callback.resolvedResult(
                                                                            toolCall);
                                                            if (resolved != null) {
                                                                return Map.entry(
                                                                        toolCall, resolved);
                                                            }
                                                            // No-op for calls the executor
                                                            // already started; queued calls
                                                            // (e.g. behind the failure in
                                                            // sequential mode) get their Start
                                                            // here so no End arrives orphaned.
                                                            callback.onStart(toolCall);
                                                            ToolResultBlock errorResult =
                                                                    ToolResultBlock.error(
                                                                            toolCall.getId(),
                                                                            "Tool execution failed:"
                                                                                    + " "
                                                                                    + errorMsg);
                                                            callback.onResult(
                                                                    toolCall, errorResult);
                                                            return Map.entry(toolCall, errorResult);
                                                        })
                                                .toList();
                                return Mono.just(errorResults);
                            });
        }

        /**
         * Resolve tool results for {@code toolCalls}, in the same order. When this call is a
         * structured-output call, any {@code generate_response} invocations are executed against
         * the per-call {@link #soTool} (never registered on the shared toolkit); all other tools go
         * through {@link Toolkit#callToolsWithCallback}.
         */
        private Mono<List<ToolResultBlock>> dispatchToolCalls(
                List<ToolUseBlock> toolCalls, ToolResultCallback callback) {
            boolean hasStructured =
                    soTool != null
                            && toolCalls.stream()
                                    .anyMatch(t -> STRUCTURED_OUTPUT_TOOL_NAME.equals(t.getName()));
            if (!hasStructured) {
                return activeToolkit.callToolsWithCallback(
                        toolCalls,
                        toolExecutionConfig,
                        ReActAgent.this,
                        buildMergedRuntimeContext(rc),
                        toolRequestConfig,
                        callback);
            }

            List<ToolUseBlock> regular =
                    toolCalls.stream()
                            .filter(t -> !STRUCTURED_OUTPUT_TOOL_NAME.equals(t.getName()))
                            .toList();
            Mono<Map<String, ToolResultBlock>> regularResults =
                    regular.isEmpty()
                            ? Mono.just(Map.of())
                            : activeToolkit
                                    .callToolsWithCallback(
                                            regular,
                                            toolExecutionConfig,
                                            ReActAgent.this,
                                            buildMergedRuntimeContext(rc),
                                            toolRequestConfig,
                                            callback)
                                    .map(
                                            list -> {
                                                Map<String, ToolResultBlock> byId = new HashMap<>();
                                                for (int i = 0; i < regular.size(); i++) {
                                                    byId.put(regular.get(i).getId(), list.get(i));
                                                }
                                                return byId;
                                            });
            return regularResults.flatMap(
                    byId ->
                            Flux.fromIterable(toolCalls)
                                    .concatMap(
                                            use -> {
                                                if (STRUCTURED_OUTPUT_TOOL_NAME.equals(
                                                        use.getName())) {
                                                    throwIfInterrupted();
                                                    return executeStructuredTool(use)
                                                            .doOnSubscribe(
                                                                    s -> callback.onStart(use))
                                                            .doOnNext(
                                                                    result ->
                                                                            callback.onResult(
                                                                                    use, result));
                                                }
                                                ToolResultBlock result = byId.get(use.getId());
                                                if (result == null) {
                                                    ToolResultBlock missing =
                                                            ToolResultBlock.error(
                                                                    use.getId(),
                                                                    "Internal error: missing tool"
                                                                            + " result for '"
                                                                            + use.getName()
                                                                            + "'");
                                                    callback.onResult(use, missing);
                                                    return Mono.just(missing);
                                                }
                                                return Mono.just(result);
                                            })
                                    .collectList());
        }

        /**
         * Execute the per-call {@code generate_response} tool for a single tool call, mirroring the
         * schema validation the executor performs for registered tools.
         */
        private Mono<ToolResultBlock> executeStructuredTool(ToolUseBlock use) {
            ToolCallParam param =
                    ToolCallParam.builder()
                            .toolUseBlock(use)
                            .input(use.getInput() == null ? Map.of() : use.getInput())
                            .agent(ReActAgent.this)
                            .runtimeContext(buildMergedRuntimeContext(rc))
                            .build();
            return ActionObservations.observe(
                    param, () -> executeStructuredToolUnobserved(use, param));
        }

        private Mono<ToolResultBlock> executeStructuredToolUnobserved(
                ToolUseBlock use, ToolCallParam param) {
            String validationError =
                    ToolValidator.validateInput(use.getContent(), soTool.getParameters());
            if (validationError != null) {
                return Mono.just(
                        ToolResultBlock.error(
                                        use.getId(),
                                        "Parameter validation failed for tool '"
                                                + STRUCTURED_OUTPUT_TOOL_NAME
                                                + "': "
                                                + validationError)
                                .withMetadata(
                                        ToolErrorMetadata.of(
                                                ToolErrorKind.INVALID_ARGUMENT,
                                                STRUCTURED_OUTPUT_TOOL_NAME)));
            }
            return soTool.callAsync(param).map(rb -> rb.withIdAndName(use.getId(), use.getName()));
        }

        /**
         * Fire PostActingEvent for a single tool result, build message and add to context.
         *
         * <p>When {@code returnDirect} is {@code true} (the whole batch is being returned
         * directly) and the hook did not stop, the tool result written to context is replaced
         * with the placeholder sentence; the full result is kept on the hook event for
         * auditing and later lifted into the closing assistant message.
         */
        private Mono<PostActingEvent> notifyPostActingHook(
                Map.Entry<ToolUseBlock, ToolResultBlock> entry, boolean returnDirect) {
            ToolUseBlock toolUse = entry.getKey();
            ToolResultBlock result = entry.getValue();
            var host = rc.get(AgentExecutionHost.class);
            return host == null
                    ? applyToolResult(toolUse, result, returnDirect)
                    : host.normalizeToolResult(rc, toolUse, result)
                            .flatMap(value -> applyToolResult(toolUse, value, returnDirect));
        }

        private Mono<PostActingEvent> applyToolResult(
                ToolUseBlock toolUse, ToolResultBlock result, boolean returnDirect) {
            // FIX: determine the final state and update ToolResultBlock before
            // adding to contextMutable(), so that history queries via
            // agent.getAgentState(ctx).contextMutable() reflect the correct
            // final state instead of always showing RUNNING.
            ToolResultState finalState = result.completedState();
            ToolResultBlock updatedResult = result.withState(finalState);

            Msg toolMsg =
                    ToolResultMessageBuilder.buildToolResultMsg(updatedResult, toolUse, getName());

            return hookDispatcher
                    .firePostActing(toolUse, updatedResult, toolkit, toolMsg)
                    .doOnNext(
                            e -> {
                                if (e.getToolResult() != updatedResult
                                        && e.getToolResultMsg() == toolMsg) {
                                    e.setToolResultMsg(
                                            ToolResultMessageBuilder.buildToolResultMsg(
                                                    e.getToolResult(), toolUse, getName()));
                                }
                                if (soTool != null
                                        && STRUCTURED_OUTPUT_TOOL_NAME.equals(toolUse.getName())
                                        && result.getMetadata() != null
                                        && Boolean.TRUE.equals(
                                                result.getMetadata().get("success"))) {
                                    soCompleted = true;
                                    soResultMsg = e.getToolResultMsg();
                                    e.stopAgent();
                                }
                                Msg resultMsg = e.getToolResultMsg();
                                if (returnDirect && !e.isStopRequested()) {
                                    if (e.getToolResult() != updatedResult
                                            || e.getToolResultMsg() != toolMsg) {
                                        log.warn(
                                                "returnDirect: discarding PostActing hook rewrite"
                                                        + " for tool '{}' - apply transformations"
                                                        + " at the tool/converter level"
                                                        + " instead",
                                                toolUse.getName());
                                    }
                                    resultMsg =
                                            buildReturnDirectPlaceholderMsg(toolUse, updatedResult);
                                    log.debug(
                                            "returnDirect: replaced tool result with placeholder"
                                                    + " for tool '{}'",
                                            toolUse.getName());
                                }
                                state.contextMutable().add(resultMsg);
                            });
        }

        /** The earliest stop-requesting event of the batch, or the last event if none stopped. */
        private PostActingEvent earliestStopOrLast(List<PostActingEvent> events) {
            return events.stream()
                    .filter(PostActingEvent::isStopRequested)
                    .findFirst()
                    .orElseGet(() -> events.get(events.size() - 1));
        }

        /**
         * Whether a single tool result may participate in the returnDirect short-circuit: the tool
         * declared {@code returnDirect = true} and its result actually executed successfully.
         * DENIED / ERROR / INTERRUPTED results must never be presented as the final answer.
         */
        private boolean isReturnDirectToolCall(Map.Entry<ToolUseBlock, ToolResultBlock> entry) {
            return isReturnDirectDeclaration(entry.getKey())
                    && entry.getValue().completedState() == ToolResultState.SUCCESS;
        }

        /**
         * Whether {@code call} targets a locally registered tool declared {@code
         * returnDirect} — the declaration alone, regardless of the outcome. This is the
         * upfront form of {@link #isReturnDirectToolCall}: batches decided by it may
         * short-circuit, so under a gate their outputs are withheld as candidate content
         * before execution reveals success.
         */
        private boolean isReturnDirectDeclaration(ToolUseBlock call) {
            AgentTool tool = toolkit.getTool(call.getName());
            return tool != null && tool.isReturnDirect();
        }

        /** Builds the placeholder tool_result, replacing only the output while keeping id/name/state. */
        private Msg buildReturnDirectPlaceholderMsg(ToolUseBlock toolUse, ToolResultBlock result) {
            ToolResultBlock placeholder =
                    placeholderResultBlock(toolUse.getId(), toolUse.getName(), result.getState());
            return ToolResultMessageBuilder.buildToolResultMsg(placeholder, toolUse, getName());
        }

        /**
         * The placeholder-shaped {@link ToolResultBlock} persisted in place of a returnDirect
         * tool's real result: same id/name/state, output swapped for the placeholder sentence.
         */
        private ToolResultBlock placeholderResultBlock(
                String id, String name, ToolResultState state) {
            return ToolResultBlock.builder()
                    .id(id)
                    .name(name)
                    .output(TextBlock.builder().text(RETURN_DIRECT_PLACEHOLDER).build())
                    .state(state)
                    .build();
        }

        /**
         * Same as {@link #finalizeReturnDirect(int, List, String, List)} without deferred
         * external results.
         */
        private Mono<Msg> finalizeReturnDirect(
                int iter, List<Map.Entry<ToolUseBlock, ToolResultBlock>> pairs, String replyId) {
            return finalizeReturnDirect(iter, pairs, replyId, null);
        }

        /**
         * Finalize a returnDirect turn: synthesize the closing assistant message, consult
         * the final-answer gate, persist the accepted (possibly replaced) message, and
         * project its certified text events after the verdict.
         *
         * <p>Shared by the in-framework path ({@code acting}) and the external-resume path
         * ({@code doCallInner}), so both produce identical message, context, return-contract,
         * and event-stream shapes. {@code replyId} correlates the projected events with the
         * originating reply (the acting replyId, or the suspended external-execution
         * request). The closing text is round-synthesized — it never streamed live — so its
         * projection is unconditional and always the accept landing point's message. The
         * placeholder tool_results already persisted in the pairing slots are not affected
         * by the gate.
         *
         * <p>{@code deferredExternalResults} carries the raw external results of a gated
         * returnDirect resume, already recorded in the journal: they are emitted publicly
         * here, before the certified projection, only when the tool result itself is
         * accepted — a replacement or retry supersedes them.
         *
         * @param iter the acting iteration; a retry re-enters reasoning at {@code iter + 1}
         * @param pairs the succeeded returnDirect tool call/result pairs
         * @param replyId reply id correlating the projected closing text events
         * @param deferredExternalResults externally supplied results that await the verdict's
         *     public emission, or {@code null}
         * @return the accepted (possibly replaced) closing message
         */
        private Mono<Msg> finalizeReturnDirect(
                int iter,
                List<Map.Entry<ToolUseBlock, ToolResultBlock>> pairs,
                String replyId,
                List<ToolResultBlock> deferredExternalResults) {
            Msg result = buildReturnDirectResultMsg(pairs);
            // Inside a native structured call a gate-raised failure must be told apart from a
            // failed native attempt: unmarked, it would fall back to the synthetic-tool path
            // and run the model again past the verdict.
            boolean nativeStructuredCall = nativeResponseFormat != null;
            return finalAnswerGateEngine.gate(
                    result,
                    iter,
                    FinishReason.RETURN_DIRECT,
                    accepted -> {
                        // The raw results correlate with the accepted candidate only; a
                        // replacement or retry supersedes them on the public stream (the
                        // journal already holds them).
                        if (deferredExternalResults != null && accepted == result) {
                            emitEvent(
                                    new ExternalExecutionResultEvent(
                                            replyId, deferredExternalResults));
                        }
                        if (accepted != result) {
                            return Mono.just(asReturnDirectClose(accepted));
                        }
                        logReturnDirect(pairs);
                        return Mono.just(accepted);
                    },
                    replyId,
                    nativeStructuredCall);
        }

        /**
         * Keeps a replacement answer within the returnDirect exit contract: the closing
         * message consumers see always carries {@link GenerateReason#TOOL_RETURN_DIRECT} and
         * the {@code _tool_return_direct} marker, whether it came from the framework or from
         * an {@code accept(replacement)} decision.
         *
         * @param replacement the gate's replacement message
         * @return the replacement stamped with the returnDirect reason and marker
         */
        private Msg asReturnDirectClose(Msg replacement) {
            Map<String, Object> metadata =
                    new HashMap<>(
                            replacement.getMetadata() != null
                                    ? replacement.getMetadata()
                                    : Map.of());
            metadata.put(MessageMetadataKeys.TOOL_RETURN_DIRECT, true);
            return replacement
                    .withMetadata(metadata)
                    .withGenerateReason(GenerateReason.TOOL_RETURN_DIRECT);
        }

        /**
         * Logs the returnDirect short-circuit: {@code info} marks that the tool result(s) were
         * returned directly as the final answer, {@code debug} adds the tool count and names.
         */
        private void logReturnDirect(List<Map.Entry<ToolUseBlock, ToolResultBlock>> pairs) {
            List<String> names = pairs.stream().map(e -> e.getKey().getName()).toList();
            log.info(
                    "returnDirect: returning tool result(s) for {} directly as the final answer",
                    String.join(", ", names));
            log.debug("returnDirect: {} tool result(s) from tools {}", pairs.size(), names);
        }

        /**
         * Synthesises the closing assistant message carrying the full tool result, mimicking the
         * final answer the model would otherwise have produced.
         *
         * <p>For multiple tools the output blocks are concatenated in execution order (= {@code
         * pairs} order = the model's tool_calls order) without inlining tool names or adding
         * separator blocks. Just like a model-generated summary, the closing message carries no
         * per-block provenance: consumers correlate blocks to tools (when needed) via block
         * order plus the tool id/name carried by the event stream's tool-result events, never
         * by assuming the turn was short-circuited.
         *
         * <p>A tool whose result contains <em>zero</em> content blocks (possible only via a custom
         * converter returning an empty output list) contributes nothing to the closing message —
         * mirroring how a model summary skips a tool that produced no output — and matches the
         * event stream, which emits no text projection for such results either. An empty-text
         * block (e.g. {@code TextBlock("")} from an MCP tool) is a block and passes through
         * unchanged. Only when the whole batch yields zero blocks is a single {@code "(no
         * output)"} placeholder inserted, keeping the closing message non-empty for providers
         * that reject empty assistant content; callers can tell it apart from a real tool
         * output via {@link GenerateReason#TOOL_RETURN_DIRECT} and the {@code
         * _tool_return_direct} metadata. Tool authors declaring {@code returnDirect} should
         * ensure successful results always carry presentable blocks, so the placeholder stays a
         * defensive fallback rather than an expected outcome.
         *
         * <p>Boundary: the message is assembled from the pre-hook execution results. Rewrites made
         * by the (deprecated, for-removal) PostActing hook are intentionally ignored, as are
         * {@code onModelCall} middleware text transformations, since no model call occurs. Use
         * the tool's result converter (or an {@code AgentTool} decorator) for content
         * transformation/redaction: transformations at the source apply uniformly to both the
         * in-framework and the external-resume path.
         */
        private Msg buildReturnDirectResultMsg(
                List<Map.Entry<ToolUseBlock, ToolResultBlock>> pairs) {
            List<ContentBlock> content = new ArrayList<>();
            for (Map.Entry<ToolUseBlock, ToolResultBlock> pair : pairs) {
                content.addAll(pair.getValue().getOutput());
            }
            if (content.isEmpty()) {
                content.add(TextBlock.builder().text("(no output)").build());
            }
            return AssistantMessage.builder()
                    .name(getName())
                    .content(content)
                    .metadata(Map.of(MessageMetadataKeys.TOOL_RETURN_DIRECT, true))
                    .generateReason(GenerateReason.TOOL_RETURN_DIRECT)
                    .build();
        }

        /**
         * Certifies the summary candidate: the PostSummary hook rewrites FIRST (like
         * PostReasoning, pre-gate), then the gate chain certifies the hook's summary, and
         * the exit's {@code GenerateReason} is re-stamped post-verdict as metadata. No
         * rewrite ships post-verdict. PostSummary failures keep the error-summary
         * fallback; gate consultation and retry-re-entry failures are marked inside the
         * gate so {@code handleSummaryError} rethrows them.
         *
         * @param summaryMsg the summary candidate straight from the summary model call
         * @param lastSessionIteration the reasoning iteration the summary re-enters from
         * @param effectiveOptions effective generate options for the hook
         * @param summaryModelName model name reported to the hook
         * @return the certified (possibly replaced, reason-stamped) summary message
         */
        private Mono<Msg> certifySummary(
                Msg summaryMsg,
                int lastSessionIteration,
                GenerateOptions effectiveOptions,
                String summaryModelName) {
            return hookDispatcher
                    .firePostSummary(summaryMsg, effectiveOptions, summaryModelName)
                    .map(postEvent -> postEvent.getSummaryMessage())
                    .flatMap(
                            hooked ->
                                    finalAnswerGateEngine.gate(
                                            hooked,
                                            lastSessionIteration,
                                            FinishReason.MAX_ITERATIONS,
                                            accepted ->
                                                    Mono.just(
                                                            accepted.withGenerateReason(
                                                                    GenerateReason.MAX_ITERATIONS)),
                                            null));
        }

        /**
         * Generate summary when max iterations reached.
         */
        protected Mono<Msg> summarizing() {
            log.debug("Maximum iterations reached. Generating summary...");

            // Handle pending tool calls that were not completed before max iterations
            List<ToolUseBlock> pendingTools =
                    MessageUtils.extractPendingToolCalls(state.contextMutable(), getName());
            if (!pendingTools.isEmpty()) {
                log.warn(
                        "Max iterations reached with {} pending tool calls. Adding error results.",
                        pendingTools.size());

                for (ToolUseBlock toolUse : pendingTools) {
                    ToolResultBlock errorResult =
                            ToolResultBlock.error(
                                    toolUse.getId(),
                                    "Tool execution cancelled because maximum iterations limit ("
                                            + maxIters
                                            + ") was reached");

                    Msg errorResultMsg =
                            ToolResultMessageBuilder.buildToolResultMsg(
                                    errorResult, toolUse, getName());
                    state.contextMutable().add(errorResultMsg);
                }
            }

            List<Msg> messageList = prepareSummaryMessages();
            GenerateOptions generateOptions = buildGenerateOptions();
            ReasoningContext context = new ReasoningContext(getName());
            Model summaryModel =
                    modelForCall(
                            rc,
                            ModelRequestPreparer.Purpose.SUMMARY,
                            finalAnswerGateEngine::publishEvent);
            publishEvent(new ExceedMaxItersEvent("", maxIters, maxIters));

            return hookDispatcher
                    .firePreSummary(
                            messageList,
                            generateOptions,
                            summaryModel.getModelName(),
                            maxIters,
                            systemMsg)
                    .flatMap(
                            preSummaryEvent -> {
                                List<Msg> effectiveMessages =
                                        MessageUtils.prependSystemMessage(
                                                preSummaryEvent.getInputMessages(),
                                                preSummaryEvent.getSystemMessage());
                                GenerateOptions effectiveOptions =
                                        preSummaryEvent.getEffectiveGenerateOptions();

                                return summaryStream(
                                                context,
                                                effectiveMessages,
                                                effectiveOptions,
                                                summaryModel)
                                        .then(
                                                Mono.defer(
                                                        () -> {
                                                            finalAnswerGateEngine.accumulateUsage(
                                                                    context.getChatUsage());
                                                            return Mono.justOrEmpty(
                                                                    context.buildFinalMessage());
                                                        }))
                                        .flatMap(
                                                msg ->
                                                        // Hook first (pre-gate), then the gate
                                                        // chain — see certifySummary.
                                                        certifySummary(
                                                                msg,
                                                                lastSessionIteration,
                                                                effectiveOptions,
                                                                summaryModel.getModelName()));
                            })
                    .onErrorResume(this::handleSummaryError);
        }

        /**
         * Stream fine-grained {@link AgentEvent}s from a model call during summarization.
         *
         * <p>Structurally identical to {@link #reasoningStream} but notifies summary-specific
         * hooks (SummaryChunkEvent) and does not pass tool schemas to the model.
         *
         * @param context   reasoning context for chunk accumulation
         * @param messages  the messages to send to the model
         * @param options   generation options
         * @param model     the model used for this summary call
         * @return event stream from the summary model call
         */
        Flux<AgentEvent> summaryStream(
                ReasoningContext context,
                List<Msg> messages,
                GenerateOptions options,
                Model model) {

            Function<ModelCallInput, Flux<AgentEvent>> summaryModelCallCore =
                    mci ->
                            hostBoundary(rc, state, AgentExecutionHost.Boundary.MODEL)
                                    .thenMany(
                                            Flux.defer(
                                                    () ->
                                                            summaryModelCallStream(
                                                                    context, mci, options)));

            return MiddlewareChain.build(
                            middlewaresAt(MiddlewareBase.ExtensionPoint.ON_MODEL_CALL),
                            ReActAgent.this,
                            rc,
                            MiddlewareBase::onModelCall,
                            summaryModelCallCore)
                    .apply(new ModelCallInput(messages, List.of(), options, model))
                    .doOnNext(finalAnswerGateEngine::publishEvent);
        }

        private Flux<AgentEvent> summaryModelCallStream(
                ReasoningContext context, ModelCallInput mci, GenerateOptions hookOptions) {

            return Flux.defer(
                    () -> {
                        String callId = UUID.randomUUID().toString().replace("-", "");
                        return prepareRequest(
                                        appendPendingRetry(mci),
                                        callId,
                                        ModelRequestPreparer.Purpose.SUMMARY)
                                .flatMapMany(
                                        prepared ->
                                                preparedSummaryModelCallStream(
                                                        context, prepared, hookOptions, callId));
                    });
        }

        private Flux<AgentEvent> preparedSummaryModelCallStream(
                ReasoningContext context,
                ModelCallInput mci,
                GenerateOptions hookOptions,
                String replyId) {

            ModelCallBlockLifecycle blockLifecycle = new ModelCallBlockLifecycle(replyId);

            Flux<AgentEvent> modelEvents =
                    Flux.defer(() -> mci.model().stream(mci.messages(), mci.tools(), mci.options()))
                            .transform(this::untilInterrupted)
                            .concatMap(
                                    chunk ->
                                            Flux.deferContextual(
                                                    parentCtx -> {
                                                        List<Msg> chunkMsgs =
                                                                context.processChunk(chunk);
                                                        if (hookDispatcher.hasHooks()) {
                                                            for (Msg msg : chunkMsgs) {
                                                                hookDispatcher
                                                                        .fireSummaryChunk(
                                                                                msg,
                                                                                context,
                                                                                hookOptions,
                                                                                mci.model()
                                                                                        .getModelName())
                                                                        .contextWrite(
                                                                                ctx ->
                                                                                        ctx.putAll(
                                                                                                parentCtx))
                                                                        .subscribe();
                                                            }
                                                        }

                                                        List<AgentEvent> events = new ArrayList<>();
                                                        for (ContentBlock block :
                                                                chunk.getContent()) {
                                                            if (block instanceof TextBlock tb) {
                                                                blockLifecycle.startText(events);
                                                                if (tb.getText() != null
                                                                        && !tb.getText()
                                                                                .isEmpty()) {
                                                                    events.add(
                                                                            new TextBlockDeltaEvent(
                                                                                    blockLifecycle
                                                                                            .replyId,
                                                                                    blockLifecycle
                                                                                            .currentTextBlockId(),
                                                                                    tb.getText()));
                                                                }
                                                            } else if (block
                                                                    instanceof ThinkingBlock tb) {
                                                                blockLifecycle.startThinking(
                                                                        events);
                                                                if (tb.getThinking() != null
                                                                        && !tb.getThinking()
                                                                                .isEmpty()) {
                                                                    events.add(
                                                                            new ThinkingBlockDeltaEvent(
                                                                                    blockLifecycle
                                                                                            .replyId,
                                                                                    blockLifecycle
                                                                                            .currentThinkingBlockId(),
                                                                                    tb
                                                                                            .getThinking()));
                                                                }
                                                            }
                                                        }
                                                        return Flux.fromIterable(events);
                                                    }));

            Flux<AgentEvent> endEvents =
                    Flux.defer(
                            () -> {
                                List<AgentEvent> events = new ArrayList<>();
                                blockLifecycle.flushAll(events);
                                events.add(new ModelCallEndEvent(replyId, context.getChatUsage()));
                                return Flux.fromIterable(events);
                            });

            return Flux.concat(Flux.just(modelCallStart(replyId)), modelEvents, endEvents);
        }

        private List<Msg> prepareSummaryMessages() {
            List<Msg> messageList = new ArrayList<>(state.contextMutable());
            messageList.add(
                    UserMessage.builder()
                            .name("user")
                            .content(
                                    TextBlock.builder()
                                            .text(
                                                    "You have failed to generate response within"
                                                            + " the maximum iterations. Now respond"
                                                            + " directly by summarizing the current"
                                                            + " situation. Distinguish what was"
                                                            + " executed, not executed, incomplete,"
                                                            + " and awaiting confirmation, citing"
                                                            + " observed results and remaining"
                                                            + " uncertainty. Do not claim the goal"
                                                            + " is complete based only on a plan,"
                                                            + " successful tool execution, or a"
                                                            + " partial subagent response. Do not"
                                                            + " retry tools or perform additional"
                                                            + " side effects while summarizing.")
                                            .build())
                            .build());
            return messageList;
        }

        private Mono<Msg> handleSummaryError(Throwable error) {
            if (error instanceof FinalAnswerGateEngine.GateError gateError) {
                // The marker is what a native structured call reads to skip its fallback;
                // elsewhere callers get the original error.
                return Mono.error(nativeResponseFormat != null ? gateError : gateError.getCause());
            }
            if (error instanceof InterruptedException) {
                return Mono.error(error);
            }
            log.error("Error generating summary", error);
            Msg errorMsg =
                    AssistantMessage.builder()
                            .name(getName())
                            .content(
                                    TextBlock.builder()
                                            .text(
                                                    String.format(
                                                            "Maximum iterations (%d) reached. Error"
                                                                    + " generating summary: %s",
                                                            maxIters, error.getMessage()))
                                            .build())
                            .metadata(Map.of(MessageMetadataKeys.SUMMARY_FAILED, true))
                            .generateReason(GenerateReason.MAX_ITERATIONS)
                            .build();
            state.contextMutable().add(errorMsg);
            return Mono.just(errorMsg);
        }

        // ==================== Helper Methods ====================

        /**
         * Check if the ReAct loop should terminate.
         *
         * <p>A response with unfinished or local tool calls continues to the acting phase.
         * Completed server tool calls do not require local execution. A tool-free response
         * finishes only when it carries visible content: empty or thinking-only responses (the
         * entire answer in the reasoning channel) loop back to reasoning, bounded by {@code
         * maxIters}, instead of silently ending the agent with an empty reply.
         *
         * @param msg The reasoning message
         * @return true if should finish, false if should continue to acting
         */
        private boolean isFinished(Msg msg) {
            if (msg == null) {
                return true;
            }
            List<ToolUseBlock> toolCalls = msg.getContentBlocks(ToolUseBlock.class);
            if (toolCalls.isEmpty()) {
                return msg.getContentBlocks(TextBlock.class).stream()
                        .anyMatch(
                                textBlock ->
                                        textBlock.getText() != null
                                                && !textBlock.getText().isBlank());
            }

            // Server tool calls are executed by the provider and their results arrive in the
            // same assistant message: if every tool call is a server tool with its result
            // present, there is nothing left to act on. A server tool call without a result
            // (e.g. pause_turn) keeps the loop running so the conversation goes back to the
            // provider to continue.
            Set<String> inlineResultIds = MessageUtils.inlineServerToolResultIds(msg);
            return toolCalls.stream()
                    .allMatch(
                            toolCall ->
                                    toolCall.isServerTool()
                                            && inlineResultIds.contains(toolCall.getId()));
        }

        private record IncompleteTaskSummary(
                long inProgressCount, long pendingCount, String activeSubject) {}

        private IncompleteTaskSummary incompleteTaskContinuationTarget(Msg eventMsg, int iter) {
            if (!isIncompleteTaskContinuationEnabled()) {
                return null;
            }
            if (soTool != null || nativeResponseFormat != null) {
                return null;
            }
            if (interruption.isInterrupted()) {
                return null;
            }
            if (!toolsAllowedInRound) {
                return null;
            }
            if (continuationSuppression != null && continuationSuppression.isSuppressed()) {
                return null;
            }
            if (!actedInCall) {
                return null;
            }
            if (iter + 1 >= maxIters) {
                return null;
            }
            if (consecutiveIncompleteTaskContinuations >= 1
                    || incompleteTaskContinuations >= maxIncompleteTaskContinuations) {
                return null;
            }
            if (Boolean.TRUE.equals(eventMsg.getMetadata().get("openai.refusal"))) {
                return null;
            }
            long inProgressCount = 0;
            long pendingCount = 0;
            boolean hasCompleted = false;
            String activeSubject = null;
            for (Task task : state.getTasksContext().snapshot().getTasks()) {
                switch (task.getState()) {
                    case PENDING -> pendingCount++;
                    case IN_PROGRESS -> {
                        inProgressCount++;
                        if (activeSubject == null) {
                            activeSubject = task.getSubject();
                        }
                    }
                    case COMPLETED -> hasCompleted = true;
                }
            }
            if (pendingCount > 0 && (inProgressCount > 0 || hasCompleted)) {
                return new IncompleteTaskSummary(inProgressCount, pendingCount, activeSubject);
            }
            return null;
        }

        private static Msg buildIncompleteTaskContinuationReminder(IncompleteTaskSummary summary) {
            StringBuilder sb = new StringBuilder();
            sb.append("<system-reminder>");
            sb.append(
                    "Your previous reply contained no tool calls, but the task list still has"
                            + " unfinished work");
            if (summary.activeSubject() != null && !summary.activeSubject().isBlank()) {
                sb.append(" (in_progress: \"")
                        .append(summary.activeSubject())
                        .append("\", pending: ")
                        .append(summary.pendingCount())
                        .append(")");
            } else {
                sb.append(" (pending: ").append(summary.pendingCount()).append(")");
            }
            sb.append(
                    ". If you only reported interim progress and still have remaining steps, call"
                            + " the next tool(s) now to continue. If all work is genuinely"
                            + " finished, or if you are blocked or waiting for user confirmation,"
                            + " explain clearly in your final answer and stop — do not fabricate"
                            + " tool outputs or bypass required user confirmations.");
            sb.append("</system-reminder>");
            return Msg.builder()
                    .role(MsgRole.USER)
                    .name("system")
                    .content(TextBlock.builder().text(sb.toString()).build())
                    .metadata(
                            Map.of(
                                    Msg.METADATA_SYNTHETIC,
                                    true,
                                    Msg.METADATA_REMINDER_KIND,
                                    "incomplete_task_continuation"))
                    .build();
        }

        /**
         * Build the synthetic {@code system} reminder injected before looping back to reasoning
         * after an empty final response.
         *
         * <p>Unlike {@code TaskReminderMiddleware}'s transient todo reminder, this reminder is
         * written into the agent context and persists in the session state (like {@code
         * SubagentsMiddleware}'s task-delivery reminder): the corrective signal stays visible to
         * later turns. Accumulation is bounded by {@code maxIters} per call.
         */
        private static Msg buildEmptyResponseReminder() {
            return Msg.builder()
                    .role(MsgRole.USER)
                    .name("system")
                    .content(TextBlock.builder().text(EMPTY_RESPONSE_REMINDER_TEXT).build())
                    .metadata(
                            Map.of(
                                    Msg.METADATA_SYNTHETIC,
                                    true,
                                    Msg.METADATA_REMINDER_KIND,
                                    "empty_response"))
                    .build();
        }

        /**
         * Build an onActing middleware chain that emits {@link AllToolsDeniedEvent}, giving
         * middlewares the opportunity to emit a {@link RequestStopEvent}. If a stop is requested,
         * the agent returns immediately; otherwise it continues to the next iteration.
         */
        private Mono<LoopState> emitAllToolsDeniedThroughMiddleware(
                List<ToolUseBlock> deniedToolCalls, int iter) {
            AtomicReference<RequestStopEvent> stopRef = new AtomicReference<>();

            Function<ActingInput, Flux<AgentEvent>> core =
                    ai -> Flux.just(new AllToolsDeniedEvent(ai.toolCalls()));

            Flux<AgentEvent> stream =
                    MiddlewareChain.build(
                                    middlewaresAt(MiddlewareBase.ExtensionPoint.ON_ACTING),
                                    ReActAgent.this,
                                    rc,
                                    MiddlewareBase::onActing,
                                    core)
                            .apply(new ActingInput(deniedToolCalls));

            return stream.doOnNext(
                            ev -> {
                                if (ev instanceof RequestStopEvent rs) {
                                    stopRef.compareAndSet(null, rs);
                                }
                            })
                    .then(
                            Mono.fromSupplier(
                                    () -> {
                                        RequestStopEvent rs = stopRef.get();
                                        if (rs != null) {
                                            Msg lastMsg =
                                                    MessageUtils.lastAssistantMessage(
                                                            state.contextMutable());
                                            GenerateReason reason =
                                                    rs.getGenerateReason() != null
                                                            ? rs.getGenerateReason()
                                                            : GenerateReason.ALL_TOOLS_DENIED;
                                            if (lastMsg != null) {
                                                return new LoopDone(
                                                        lastMsg.withGenerateReason(reason));
                                            }
                                            return new LoopDone(
                                                    Msg.builder()
                                                            .role(MsgRole.ASSISTANT)
                                                            .textContent("")
                                                            .generateReason(reason)
                                                            .build());
                                        }
                                        return new ReasoningStep(iter + 1, false);
                                    }));
        }

        /**
         * Extract tool calls from the most recent assistant message.
         */
        private List<ToolUseBlock> extractRecentToolCalls() {
            return MessageUtils.extractRecentToolCalls(state.contextMutable(), getName());
        }

        // ==================== Tool call state helpers (Permission HITL) ====================

        /**
         * Locate the last assistant Msg in context and replace the {@code state} of every
         * {@link ToolUseBlock} whose id matches the given map's key. Mirrors Python's
         * {@code _update_tool_call_state} but operates in bulk to minimise list rebuilds.
         */
        private void updateToolCallStates(Map<String, ToolCallState> updates) {
            if (updates == null || updates.isEmpty()) {
                return;
            }
            Msg lastAssistant = MessageUtils.lastAssistantMessage(state.contextMutable());
            if (lastAssistant == null) {
                return;
            }
            Map<String, ToolUseBlock> replacements = new HashMap<>();
            for (ToolUseBlock toolUse : lastAssistant.getContentBlocks(ToolUseBlock.class)) {
                ToolCallState newState = updates.get(toolUse.getId());
                if (newState != null) {
                    replacements.put(toolUse.getId(), toolUse.withState(newState));
                }
            }
            MessageUtils.replaceToolUseBlocks(state.contextMutable(), replacements);
        }

        /** The ToolUseBlocks in the last assistant Msg that are in ASKING state (HITL pending). */
        private List<ToolUseBlock> askingToolCalls(Set<String> pendingIds) {
            Msg last = MessageUtils.lastAssistantMessage(state.contextMutable());
            if (last == null) {
                return List.of();
            }
            return last.getContentBlocks(ToolUseBlock.class).stream()
                    .filter(
                            call ->
                                    call.getState() == ToolCallState.ASKING
                                            && pendingIds.contains(call.getId()))
                    .toList();
        }
    }

    protected GenerateOptions buildGenerateOptions() {
        // Start with user-configured generateOptions if available
        GenerateOptions baseOptions = generateOptions;

        // Layer the agent-level retry budget underneath explicit per-call settings.
        if (modelConfig != null) {
            GenerateOptions retryBudgetOptions =
                    GenerateOptions.builder()
                            .executionConfig(
                                    ExecutionConfig.builder()
                                            .maxAttempts(modelConfig.maxRetries())
                                            .build())
                            .build();
            baseOptions = GenerateOptions.mergeOptions(baseOptions, retryBudgetOptions);
        }

        // If modelExecutionConfig is set, merge it into the options
        if (modelExecutionConfig != null) {
            GenerateOptions execConfigOptions =
                    GenerateOptions.builder().executionConfig(modelExecutionConfig).build();
            baseOptions = GenerateOptions.mergeOptions(execConfigOptions, baseOptions);
        }

        return baseOptions != null ? baseOptions : GenerateOptions.builder().build();
    }

    private Model modelForCall(
            RuntimeContext callContext,
            ModelRequestPreparer.Purpose purpose,
            Consumer<AgentEvent> events) {
        // Per-call selection: the context's modelId when set (fails fast on unresolvable ids),
        // otherwise the build-time default. Runtime provider failures of the selected model are
        // still covered by the configured fallback model below.
        Model callModel = getModel(callContext);
        Model fallbackModel = modelConfig.fallbackModel();
        if (fallbackModel == null) {
            return RecordedModels.wrap(callModel, callContext, purpose.name());
        }
        var invocation = callContext == null ? null : callContext.get(ModelInvocation.class);
        if (invocation != null && invocation.resumingFallback(purpose.name())) {
            return RecordedModels.wrap(fallbackModel, callContext, purpose.name());
        }
        FailoverListener failoverListener = modelConfig.failoverListener();

        AtomicReference<Model> activeModel = new AtomicReference<>(callModel);
        return new RecordedModels.ManagedModel() {
            @Override
            public Flux<ChatResponse> stream(
                    List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                // Route synchronous model setup failures through the same first-signal fallback.
                Flux<ChatResponse> primaryFlux =
                        Flux.defer(
                                () -> {
                                    activeModel.set(callModel);
                                    return RecordedModels.wrap(
                                            callModel, callContext, purpose.name())
                                            .stream(messages, tools, options);
                                });
                return primaryFlux.switchOnFirst(
                        (signal, flux) -> {
                            if (signal.isOnError()) {
                                Throwable error = signal.getThrowable();
                                if (error instanceof AgentExecutionHost.Paused
                                        || JournalException.causedBy(error)
                                        || (invocation != null
                                                && !invocation.beginFallback(
                                                        purpose.name(), error))) return flux;
                                InvocationRecorder recorder = InvocationRecorder.from(callContext);
                                if (recorder != null)
                                    recorder.append(
                                            "model/retry",
                                            Map.of(
                                                    "reason",
                                                    "fallback",
                                                    "from",
                                                    callModel.getModelName(),
                                                    "to",
                                                    fallbackModel.getModelName()));
                                activeModel.set(fallbackModel);
                                log.warn(
                                        "Primary model {} failed, switching to fallback {}",
                                        callModel.getModelName(),
                                        fallbackModel.getModelName(),
                                        error);
                                notifyFailover(failoverListener, callModel, error);
                                if (modelRequestPreparer == null) {
                                    return RecordedModels.wrap(
                                            fallbackModel, callContext, purpose.name())
                                            .stream(messages, tools, options);
                                }
                                RuntimeContext rc =
                                        callContext == null ? RuntimeContext.empty() : callContext;
                                String callId = UUID.randomUUID().toString().replace("-", "");
                                String key =
                                        ModelRequestPreparer.MANIFEST_ATTRIBUTE_PREFIX + callId;
                                return Mono.defer(
                                                () ->
                                                        modelRequestPreparer.prepareObserved(
                                                                ReActAgent.this,
                                                                rc,
                                                                new ModelCallInput(
                                                                        messages,
                                                                        tools,
                                                                        options,
                                                                        fallbackModel),
                                                                callId,
                                                                purpose,
                                                                events))
                                        .switchIfEmpty(
                                                Mono.error(
                                                        new IllegalStateException(
                                                                "Fallback preparation returned no"
                                                                        + " request")))
                                        .flatMapMany(
                                                prepared -> {
                                                    ModelCallStartEvent start =
                                                            new ModelCallStartEvent(callId);
                                                    Object manifest = rc.get(key);
                                                    rc.put(key, null);
                                                    if (manifest != null)
                                                        start.withMetadataEntry(
                                                                "contextManifest", manifest);
                                                    events.accept(start);
                                                    return Flux.defer(
                                                                    () ->
                                                                            RecordedModels.wrap(
                                                                                    prepared
                                                                                            .model(),
                                                                                    rc,
                                                                                    purpose.name())
                                                                                    .stream(
                                                                                            prepared
                                                                                                    .messages(),
                                                                                            prepared
                                                                                                    .tools(),
                                                                                            prepared
                                                                                                    .options()))
                                                            .doFinally(
                                                                    ignored ->
                                                                            events.accept(
                                                                                    new ModelCallEndEvent(
                                                                                            callId,
                                                                                            null)));
                                                })
                                        .doFinally(ignored -> rc.put(key, null));
                            }
                            return flux;
                        });
            }

            @Override
            public String getModelName() {
                return activeModel.get().getModelName();
            }

            @Override
            public boolean supportsNativeStructuredOutput() {
                return activeModel.get().supportsNativeStructuredOutput();
            }

            @Override
            public int getContextWindowSize() {
                return activeModel.get().getContextWindowSize();
            }
        };
    }

    /**
     * Notifies the failover listener at the switch site. An exception from the listener is
     * contained here: it is logged and does not affect the switch or the fallback call that
     * follows.
     */
    private static void notifyFailover(FailoverListener listener, Model primary, Throwable error) {
        if (listener == null) {
            return;
        }
        try {
            listener.onFailover(primary, error);
        } catch (Exception e) {
            log.warn("Failover listener threw an exception, ignoring", e);
        }
    }

    @Override
    protected Mono<Msg> handleInterrupt(InterruptContext context, Msg... originalArgs) {
        return Mono.deferContextual(
                cv -> {
                    CallExecution scope = scopeFrom(cv);
                    // Resolve the source from this execution's own interrupt signal.
                    InterruptSource source = scope.interruption.getSource();
                    if (source == InterruptSource.SYSTEM) {
                        String requestId =
                                (String) cv.getOrDefault(AgentBase.SHUTDOWN_REQUEST_ID_KEY, null);
                        shutdownManager.saveOnInterruptObserved(requestId);
                        return Mono.error(new AgentShuttingDownException());
                    }
                    // Reconcile any pending tool calls before appending the recovery message.
                    // The tool_use written during reasoning would otherwise be persisted with no
                    // matching tool result, leaving the AgentState inconsistent for the next run.
                    if (scope.undeliveredPrompt != null
                            && scope.pendingPrompt
                                    instanceof RequireExternalExecutionEvent pending) {
                        scope.endInterruptedExternalTools(pending);
                    }
                    if (!scope.reconcileStoppedTools()) {
                        scope.synthesizeErrorResultsForPendingToolCalls(ToolResultState.ERROR);
                    }
                    scope.state.setFinalAnswerRetry(null);
                    String recoveryText =
                            "I noticed that you have interrupted me. What can I do for you?";
                    Msg recoveryMsg =
                            AssistantMessage.builder()
                                    .name(getName())
                                    .content(TextBlock.builder().text(recoveryText).build())
                                    .generateReason(GenerateReason.INTERRUPTED)
                                    .build();
                    scope.state.contextMutable().add(recoveryMsg);
                    return saveStateToSession(scope)
                            .thenReturn(recoveryMsg)
                            .onErrorResume(
                                    e -> {
                                        log.warn(
                                                "Failed to save agent state after user interrupt",
                                                e);
                                        return Mono.just(recoveryMsg);
                                    });
                });
    }

    @Override
    protected Mono<Void> doObserve(Msg msg) {
        if (msg != null && journalEnabled()) {
            return Mono.<Void>fromRunnable(
                            () ->
                                    updateAgentState(
                                            null,
                                            "message_observed",
                                            state -> state.contextMutable().add(msg)))
                    .subscribeOn(ModelSchedulers.requests());
        }
        if (msg != null) {
            getAgentState().contextMutable().add(msg);
        }
        return Mono.empty();
    }

    // ==================== Getters ====================

    /** Returns this agent's toolkit; request-specific views do not mutate its registry. */
    public Toolkit getToolkit() {
        return toolkit;
    }

    /**
     * Returns the builder-configured baseline {@link SkillFilter} for this agent's skill view.
     * Never {@code null}: an unset builder filter defaults to {@link SkillFilter#all()}. The
     * auto-installed {@link DynamicSkillMiddleware} applies this baseline; per-call overlays
     * supplied via {@code RuntimeContext.get(SkillFilter.class)} compose on top of it.
     */
    public SkillFilter getSkillFilter() {
        return skillFilter;
    }

    /**
     * Returns the builder-configured stable directory for skill materialisation, or
     * {@code null} when unset — consumers then fall back to their own temporary allocation.
     */
    public Path getSkillWorkDir() {
        return skillWorkDir;
    }

    public String getSysPrompt() {
        return sysPrompt;
    }

    /**
     * Plain accessor for the builder-configured {@link Model} instance: performs no resolution
     * and no fallback, and returns {@code null} when the agent was configured with a model
     * identity string ({@link Builder#model(String)}). For the model effective on a call use
     * {@link #getModel(RuntimeContext)}; for the configured identity use {@link
     * #getModelIdentity()}.
     */
    public Model getModel() {
        return model;
    }

    /**
     * Returns the builder-configured model identity string, or {@code null} when a {@link
     * Model} instance was configured directly.
     *
     * @see Builder#model(String)
     */
    public String getModelIdentity() {
        return modelIdentity;
    }

    /**
     * Returns the model effective for a call carrying {@code ctx}, by priority: a {@link Model}
     * pinned on the context's typed bag ({@code ctx.put(Model.class, ...)} — pinned by the
     * caller, or memoized at run entry by the {@code call()}/{@code streamEvents()} pipeline),
     * then this agent's identity string resolved through {@link ModelRegistry}, then the
     * configured {@link Model} instance.
     *
     * <p>The {@code Model.class} slot of {@link RuntimeContext} is intentionally the generic
     * typed channel, not a private framework flag: the caller may pin a per-call selection,
     * and middleware or tools may replace the model mid-run through the same {@code
     * ctx.put(Model.class, ...)} call to adapt to per-request business needs — RuntimeContext
     * content is designed to be reworked mid-run by middleware. What the framework itself
     * guarantees is narrower: the pipeline resolves the identity once at run entry, memoizes
     * the result into {@code ctx}, and from then on every model boundary of the run is a plain
     * read of the slot — the framework never re-resolves or switches the model on its own
     * mid-response; a fresh context re-resolves. Run-entry resolution happens on a
     * boundedElastic scheduler ({@code ModelRegistry.resolve} may run a factory), so the
     * subscriber's thread — possibly a Reactor event loop — is never blocked. A
     * set-but-unresolvable identity throws {@link IllegalArgumentException} — an explicit
     * model choice fails loudly rather than silently falling back (wrong model, wrong
     * credentials in multi-tenant setups).
     *
     * @param ctx the per-call runtime context (may be {@code null}, meaning no per-call pin
     *     and no memoization)
     */
    public Model getModel(RuntimeContext ctx) {
        if (ctx != null) {
            Model pinned = ctx.get(Model.class);
            if (pinned != null) {
                return pinned;
            }
        }
        Model resolved;
        if (modelIdentity != null) {
            // Composite contextId@modelId and plain registry strings both resolve here; a
            // named reference carries its own (contextId, modelId) pairing, so per-call
            // switching needs no agent-level context assumptions.
            resolved = ModelRegistry.resolve(modelIdentity);
        } else {
            resolved =
                    Objects.requireNonNull(model, "agent has neither a model nor a modelIdentity");
        }
        if (ctx != null) {
            ctx.put(Model.class, resolved); // memoize: decided once at the start of the run
        }
        return resolved;
    }

    public int getMaxIters() {
        return maxIters;
    }

    /**
     * Gets the configured generation options for this agent.
     *
     * @return The generation options, or null if not configured
     */
    public GenerateOptions getGenerateOptions() {
        return generateOptions;
    }

    /**
     * @deprecated Use {@link #getAgentState(RuntimeContext)} or
     *     {@link #getAgentState(String, String)} with explicit session identity.
     *     This method delegates to the default session slot.
     */
    @Deprecated
    @Override
    public AgentState getAgentState() {
        return getAgentState(null, defaultSessionId);
    }

    /**
     * Returns the {@link AgentState} for the session identified by the given {@link RuntimeContext}.
     *
     * @param ctx the runtime context (uses {@code getUserId()} and {@code getSessionId()})
     * @return the agent state for the identified session
     */
    public AgentState getAgentState(RuntimeContext ctx) {
        if (InvocationRecorder.from(ctx) != null && ctx.getAgentState() != null)
            return ctx.getAgentState();
        RuntimeContext context = stateContext(ctx);
        if (journalEnabled()) return nativeWorkingCopy(context);
        ThreadKey key = threadKey(context);
        String slot = key.storagePath();
        return stateCache.computeIfAbsent(
                slot,
                ignored -> {
                    VersionedState<AgentState> versioned =
                            loadOrCreateAgentStateForSlot(
                                    stateStore,
                                    key,
                                    context.getUserId(),
                                    context.getSessionId(),
                                    initialPermissionContext,
                                    initialActiveToolGroups);
                    slotVersions.put(slot, versioned.version());
                    return versioned.value();
                });
    }

    /**
     * Reads native state from the committed log, returning a detached working copy. The optional
     * get/mutate/save compatibility path rejects stale copies when saved. Prefer
     * {@link #updateAgentState(RuntimeContext, String, Consumer)} for administrative mutations.
     * Standalone agents without a native log retain the state-store cache behavior.
     */
    public AgentState getAgentState(String userId, String sessionId) {
        return getAgentState(stateContext(userId, sessionId));
    }

    private AgentState nativeWorkingCopy(RuntimeContext ctx) {
        ThreadStateAccess.Snapshot snapshot = inspectThreadState(ctx);
        ThreadKey key = threadKey(ctx);
        String slot = key.storagePath();
        if (usesStandaloneMainStateStore(ctx, key)) {
            slotVersions.put(
                    slot,
                    loadStoredAgentState(stateStore, key, ctx.getUserId(), key.sessionId())
                            .version());
        }
        nativeStateCopies.put(slot, snapshot);
        return snapshot.state();
    }

    private RuntimeContext stateContext(RuntimeContext context) {
        RuntimeContext source = context == null ? RuntimeContext.empty() : context;
        String sid = source.getSessionId();
        return RuntimeContext.builder(source)
                .sessionId(sid == null || sid.isBlank() ? defaultSessionId : sid)
                .build();
    }

    private RuntimeContext stateContext(String userId, String sessionId) {
        return RuntimeContext.builder()
                .userId(userId)
                .sessionId(sessionId == null || sessionId.isBlank() ? defaultSessionId : sessionId)
                .build();
    }

    private AgentState initialState(RuntimeContext context) {
        ThreadKey key = threadKey(context);
        if (usesStandaloneMainStateStore(context, key)) {
            VersionedState<AgentState> stored =
                    loadStoredAgentState(
                            stateStore, key, context.getUserId(), context.getSessionId());
            if (stored.isPresent()) return stored.value();
        }
        return freshState(initialPermissionContext, key, initialActiveToolGroups);
    }

    /** Inspects a detached native state snapshot without changing history or local working copies. */
    public ThreadStateAccess.Snapshot inspectThreadState(RuntimeContext context) {
        RuntimeContext ctx = stateContext(context);
        if (!journalEnabled())
            throw new IllegalStateException("Native session history is disabled");
        return ThreadStateAccess.read(threadJournal(ctx), () -> initialState(ctx));
    }

    /**
     * Applies an administrative change to the latest state and persists it immediately. Native
     * sessions acquire the writer lease, reject active executions, and commit a checkpoint. The
     * callback must be short and must not invoke models/tools or perform external side effects.
     */
    public AgentState updateAgentState(
            RuntimeContext context, String reason, Consumer<AgentState> mutation) {
        Objects.requireNonNull(mutation, "mutation");
        RuntimeContext ctx = stateContext(context);
        if (journalEnabled()) {
            ThreadKey key = threadKey(ctx);
            AtomicLong expectedVersion = new AtomicLong(AgentStateStore.UNVERSIONED);
            ThreadStateAccess.Snapshot result =
                    ThreadStateAccess.update(
                            threadJournal(ctx),
                            () -> initialState(ctx),
                            reason,
                            state -> {
                                // Capture before the mutation so intervening mirror writes
                                // conflict.
                                if (usesStandaloneMainStateStore(ctx, key))
                                    expectedVersion.set(
                                            loadStoredAgentState(
                                                            stateStore,
                                                            key,
                                                            ctx.getUserId(),
                                                            key.sessionId())
                                                    .version());
                                mutation.accept(state);
                            });
            mirrorMainThreadState(ctx, result.state(), expectedVersion.get());
            clearStateCache(ctx);
            return result.state();
        }
        AgentState state = getAgentState(ctx);
        mutation.accept(state);
        permissionEngineCache.put(slotKey(ctx), new PermissionEngine(state.getPermissionContext()));
        saveAgentState(ctx);
        return state;
    }

    /**
     * Clears all locally cached per-session state and permission engines.
     *
     * <p>This only releases the in-memory cache held by this agent. It does not delete or modify
     * any state in the configured {@link AgentStateStore}. A later {@code getAgentState(...)} or
     * {@code call(...)} reloads the session from the store when one is configured.
     *
     * <p>Call this after the agent's in-flight calls have completed. Existing callers that still
     * hold an {@link AgentState} reference, or an in-flight call that captured one, may continue
     * to retain that object until those references are released.
     */
    public void clearStateCache() {
        stateCache.clear();
        nativeStateCopies.clear();
        permissionEngineCache.clear();
        slotVersions.clear();
    }

    /**
     * Clears the locally cached state and permission engine for the session identified by
     * {@code ctx}.
     *
     * @param ctx runtime context identifying the session; a missing session id uses the default
     *     session id
     */
    public void clearStateCache(RuntimeContext ctx) {
        String slot = slotKey(ctx);
        stateCache.remove(slot);
        nativeStateCopies.remove(slot);
        permissionEngineCache.remove(slot);
        slotVersions.remove(slot);
    }

    /**
     * Clears the locally cached state and permission engine for one {@code (userId, sessionId)}
     * slot.
     *
     * <p>This only releases local references. It does not delete the corresponding state from
     * the configured {@link AgentStateStore}; the next access reloads the persisted state.
     *
     * @param userId user identity for the slot ({@code null} = anonymous / single-tenant)
     * @param sessionId session identity; {@code null} or blank uses the default session id
     */
    public void clearStateCache(String userId, String sessionId) {
        clearStateCache(stateContext(userId, sessionId));
    }

    /**
     * Clears the model-visible conversation context for the session identified by {@code ctx}.
     *
     * <p>The session identity, permission configuration, tool state, tasks, and plan-mode state
     * are preserved. When an {@link AgentStateStore} is configured and the session has already
     * been persisted, the latest persisted state is reloaded before clearing so only the
     * conversation messages and any compaction summary are removed. The updated state is persisted
     * immediately.
     *
     * <p>Native sessions record the reset as a checkpoint and reject active writers or pending
     * interactions. Standalone state-store sessions with neither cached nor persisted state are
     * left unchanged.
     *
     * <p>This method does not cancel an in-flight call. Invoke it after the session's current call
     * has completed so that the next call reliably starts with an empty conversation context.
     *
     * @param ctx runtime context identifying the session; a missing session id uses the default
     *     session id
     */
    public void clearContext(RuntimeContext ctx) {
        RuntimeContext context = stateContext(ctx);
        if (journalEnabled()) {
            clearNativeContext(context);
            return;
        }
        ThreadKey key = threadKey(context);
        String slot = key.storagePath();
        AgentState state = stateCache.get(slot);
        if (stateStore != null) {
            VersionedState<AgentState> persisted =
                    stateStore.getVersioned(
                            key.userId(),
                            key.sessionId(),
                            key.stateEntry("agent_state"),
                            AgentState.class);
            if (persisted.isPresent()) {
                validateStateIdentity(key, persisted.value());
                state = persisted.value();
                stateCache.put(slot, state);
                slotVersions.put(slot, persisted.version());
            }
        }
        if (state == null) return;
        state.contextMutable().clear();
        state.setFinalAnswerRetry(null);
        state.setSummary("");
        saveAgentState(context);
    }

    /**
     * Clears the model-visible conversation context for one {@code (userId, sessionId)} session.
     *
     * <p>The session keeps the same identity. Unlike creating a new session, this only removes
     * the conversation messages and compaction summary, so permission configuration, tool state,
     * tasks, and plan-mode state remain available. When an {@link AgentStateStore} is configured
     * and the session has already been persisted, the latest persisted state is reloaded before
     * clearing. The updated state is persisted immediately.
     *
     * <p>Native sessions record the reset as a checkpoint and reject active writers or pending
     * interactions. Standalone state-store sessions with neither cached nor persisted state are
     * left unchanged.
     *
     * <p>This method does not cancel an in-flight call. Invoke it after the session's current call
     * has completed so that the next call reliably starts with an empty conversation context.
     *
     * @param userId user identity for the slot ({@code null} = anonymous / single-tenant)
     * @param sessionId session identity; {@code null} or blank uses the default session id
     */
    public void clearContext(String userId, String sessionId) {
        clearContext(stateContext(userId, sessionId));
    }

    private void clearNativeContext(RuntimeContext context) {
        updateAgentState(
                context,
                "context_cleared",
                state -> {
                    state.contextMutable().clear();
                    state.setFinalAnswerRetry(null);
                    state.setSummary("");
                });
    }

    /**
     * Switches the {@link PermissionMode} for the given {@code (userId, sessionId)} session at
     * runtime and rebuilds that session's cached {@link PermissionEngine} so the change takes
     * effect on the next tool evaluation. The configured rules and working directories are
     * preserved; only the mode changes. The change is persisted so the next {@code call} on that
     * session sees it.
     *
     * <p>Use this to implement a deliberate, user-initiated "bypass permissions" toggle (pass
     * {@link PermissionMode#BYPASS}) or to restore stricter enforcement afterwards (pass
     * {@link PermissionMode#DEFAULT}). {@code BYPASS} disables all rule evaluation, so it should be
     * an explicit, per-session action and is best paired with a sandboxed environment.
     *
     * <p>Native sessions reject changes while an execution holds the writer lease. Standalone
     * state-store sessions retain their current call engine until the next call.
     *
     * @param userId user identity for the slot (may be {@code null})
     * @param sessionId session identity (falls back to the default session id when {@code null})
     * @param mode the permission mode to switch to
     */
    public void setPermissionMode(String userId, String sessionId, PermissionMode mode) {
        setPermissionMode(stateContext(userId, sessionId), mode);
    }

    /**
     * Replaces the permission context for one {@code (userId, sessionId)} slot, rebuilds that
     * slot's permission engine, and persists the updated state.
     *
     * <p>Native sessions reject changes while an execution holds the writer lease. The replacement
     * applies to subsequent calls on this slot and does not affect other sessions.
     *
     * @param userId user identity for the slot (may be {@code null})
     * @param sessionId session identity (falls back to the default session id when {@code null})
     * @param permissionContext complete replacement context
     */
    public void replacePermissionContext(
            String userId, String sessionId, PermissionContextState permissionContext) {
        replacePermissionContext(stateContext(userId, sessionId), permissionContext);
    }

    public void replacePermissionContext(
            RuntimeContext context, PermissionContextState permissionContext) {
        Objects.requireNonNull(permissionContext, "permissionContext");
        updateAgentState(
                context,
                "permission_context_replaced",
                state -> state.setPermissionContext(permissionContext));
    }

    /**
     * Switches the {@link PermissionMode} for the session identified by the given
     * {@link RuntimeContext}. See {@link #setPermissionMode(String, String, PermissionMode)}.
     *
     * @param ctx the runtime context identifying the session
     * @param mode the permission mode to switch to
     */
    public void setPermissionMode(RuntimeContext ctx, PermissionMode mode) {
        Objects.requireNonNull(mode, "mode");
        updateAgentState(
                ctx,
                "permission_mode_changed",
                state -> state.setPermissionContext(state.getPermissionContext().withMode(mode)));
    }

    /**
     * Returns the current {@link PermissionMode} for the given {@code (userId, sessionId)} session.
     *
     * @param userId user identity for the slot (may be {@code null})
     * @param sessionId session identity (falls back to the default session id when {@code null})
     * @return the session's current permission mode
     */
    public PermissionMode getPermissionMode(String userId, String sessionId) {
        String sid = (sessionId == null || sessionId.isBlank()) ? defaultSessionId : sessionId;
        return getAgentState(userId, sid).getPermissionContext().getMode();
    }

    /**
     * Persists the cached {@link AgentState} for the session identified by the given
     * {@link RuntimeContext}. No-op when no store is configured or the session has never
     * been loaded.
     *
     * @param ctx the runtime context identifying the session to save
     */
    public void saveAgentState(RuntimeContext ctx) {
        InvocationRecorder recorder = InvocationRecorder.from(ctx);
        if (recorder != null && ctx.getAgentState() != null) {
            recorder.checkpointNow(ctx.getAgentState(), "explicit_state_save");
            return;
        }
        RuntimeContext context = stateContext(ctx);
        if (journalEnabled()) {
            saveNativeWorkingCopy(context);
            return;
        }
        if (stateStore == null) return;
        ThreadKey key = threadKey(context);
        String slot = key.storagePath();
        AgentState state = stateCache.get(slot);
        if (state != null)
            persistAgentStateCas(
                    key,
                    context.getUserId(),
                    context.getSessionId(),
                    state,
                    slotVersions.getOrDefault(slot, AgentStateStore.UNVERSIONED),
                    state.getContext().size());
    }

    /**
     * Saves the detached native working copy only if its original committed prefix is still
     * current. A concurrent writer or stale copy is rejected. For standalone state-store agents,
     * persists the cached state using the configured conflict policy. A missing working copy is
     * a no-op. Prefer {@link #updateAgentState(RuntimeContext, String, Consumer)} for new code.
     */
    public void saveAgentState(String userId, String sessionId) {
        saveAgentState(stateContext(userId, sessionId));
    }

    private void saveNativeWorkingCopy(RuntimeContext ctx) {
        String slot = slotKey(ctx);
        ThreadStateAccess.Snapshot snapshot = nativeStateCopies.get(slot);
        if (snapshot != null) {
            ThreadStateAccess.Snapshot saved =
                    ThreadStateAccess.replace(
                            threadJournal(ctx),
                            () -> initialState(ctx),
                            "explicit_state_save",
                            snapshot);
            nativeStateCopies.replace(
                    slot,
                    snapshot,
                    new ThreadStateAccess.Snapshot(saved.asOfSeq(), snapshot.state()));
            mirrorMainThreadState(
                    ctx,
                    saved.state(),
                    slotVersions.getOrDefault(slot, AgentStateStore.UNVERSIONED));
        }
    }

    /** Returns how many optimistic-concurrency conflicts have been observed on this agent. */
    public long getStateConflictCount() {
        return stateConflictCount.get();
    }

    /** Returns the configured {@link ConflictPolicy} for agent_state saves. */
    public ConflictPolicy getConflictPolicy() {
        return conflictPolicy;
    }

    /** Returns the {@link AgentStateStore} configured for state persistence, or {@code null}. */
    public AgentStateStore getStateStore() {
        return stateStore;
    }

    /**
     * Returns the builder-time fallback {@code sessionId}, used when a call's
     * {@link RuntimeContext} carries no {@code sessionId}.
     */
    public String getDefaultSessionId() {
        return defaultSessionId;
    }

    /** Returns the model-call configuration (retries, timeouts). */
    public ModelConfig getModelConfig() {
        return modelConfig;
    }

    /** Returns the reasoning-loop configuration (maxIters, stopOnReject). */
    public ReactConfig getReactConfig() {
        return reactConfig;
    }

    /** @deprecated Use {@code getAgentState(userId, sessionId).getPermissionContext()} instead. */
    @Deprecated
    public PermissionEngine getPermissionEngine() {
        String slot = slotKey(null, defaultSessionId);
        AgentState s = getAgentState(null, defaultSessionId);
        return permissionEngineCache.computeIfAbsent(
                slot, k -> new PermissionEngine(s.getPermissionContext()));
    }

    /** @deprecated Use {@code getAgentState(userId, sessionId).getPermissionContext()} instead. */
    @Deprecated
    public PermissionContextState getPermissionContext() {
        return getAgentState().getPermissionContext();
    }

    /** Returns the immutable list of registered middlewares. */
    public List<MiddlewareBase> getMiddlewares() {
        return middlewares;
    }

    public ModelRequestPreparer getModelRequestPreparer() {
        return modelRequestPreparer;
    }

    /** Returns the per-model-call {@link ExecutionConfig}, or {@code null} if none was set. */
    public ExecutionConfig getModelExecutionConfig() {
        return modelExecutionConfig;
    }

    /** Returns the per-tool-call {@link ExecutionConfig}, or {@code null} if none was set. */
    public ExecutionConfig getToolExecutionConfig() {
        return toolExecutionConfig;
    }

    /** Returns the {@link ToolExecutionContext} bound at build time, or {@code null} if none. */
    public ToolExecutionContext getToolExecutionContext() {
        return toolExecutionContext;
    }

    /**
     * Returns whether pending-tool-call recovery is enabled (HITL: resume tool calls left in
     * a pending state across {@code call()} invocations).
     */
    public boolean isPendingToolRecoveryEnabled() {
        return enablePendingToolRecovery;
    }

    /**
     * Returns the maximum number of automatic incomplete-task continuation nudges allowed within a
     * single call ({@code 0} when disabled).
     */
    public int getMaxIncompleteTaskContinuations() {
        return maxIncompleteTaskContinuations;
    }

    /** Returns the system prompt (alias for {@link #getSysPrompt()}). */
    public String getSystemPrompt() {
        return sysPrompt;
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public void close() {
        // Release the ShutdownStateSaver registered in the constructor so that ephemeral /
        // per-call agent instances are not retained by GracefulShutdownManager.stateSavers.
        shutdownManager.unbindStateSaver(this);
        clearStateCache();
    }

    // ==================== Builder ====================

    public static class Builder {
        private boolean journalEnabled = true;

        /** Enable native Thread journal persistence when a journal store is configured. */
        public Builder journalEnabled(boolean enabled) {
            this.journalEnabled = enabled;
            return this;
        }

        private ThreadJournalStore threadJournalStore;
        private String journalAgentId;

        public Builder journalAgentId(String agentId) {
            this.journalAgentId = Objects.requireNonNull(agentId);
            return this;
        }

        /** Makes the native log authoritative for this agent's session state. */
        public Builder threadJournalStore(ThreadJournalStore store) {
            this.threadJournalStore = Objects.requireNonNull(store);
            return this;
        }

        String name;
        String agentId;
        String description;
        String sysPrompt;
        Model model;
        String modelIdentity;
        Toolkit toolkit = new Toolkit();

        int maxIters = 10;
        ExecutionConfig modelExecutionConfig;
        ExecutionConfig toolExecutionConfig;
        GenerateOptions generateOptions;
        private boolean validateStructuredOutput = true;
        final Set<Hook> hooks = new LinkedHashSet<>();
        private final List<MiddlewareBase> middlewares = new ArrayList<>();
        private ModelRequestPreparer modelRequestPreparer;
        private ActionObserver actionObserver;

        /** Install acknowledged action recording. Unconfigured ReAct agents keep their normal loop. */
        public Builder actionObserver(ActionObserver observer) {
            this.actionObserver = Objects.requireNonNull(observer);
            return this;
        }

        /** Installs the final request preparation boundary, outside the middleware onion. */
        public Builder modelRequestPreparer(ModelRequestPreparer preparer) {
            this.modelRequestPreparer = Objects.requireNonNull(preparer);
            return this;
        }

        private boolean enableMetaTool = false;
        private boolean taskListEnabled = false;
        private boolean taskRequirementsEnabled = false;

        /** Enables candidate requirement proposals independently from todo tracking. */
        public Builder enableTaskRequirements(boolean enabled) {
            taskRequirementsEnabled = enabled;
            return this;
        }

        private ToolExecutionContext toolExecutionContext;
        private boolean enablePendingToolRecovery = false;
        private int maxIncompleteTaskContinuations = 0;

        // 2.0 core fields
        private PermissionContextState permissionContext;

        // Flat setters backing ModelConfig / ReactConfig values
        private Integer flatMaxRetries;
        private Model flatFallbackModel;
        private FailoverListener flatFailoverListener;
        private Boolean flatStopOnReject;
        private AgentStateStore stateStore;
        private ConflictPolicy conflictPolicy;
        private String defaultSessionId;

        // ==================== 1.x legacy compatibility fields ====================
        // Below fields back the deprecated `longTermMemory(...)`, `knowledge(...)`,
        // `skillBox(...)` setters. They are consumed by configureXxx() during build() so
        // legacy 1.x user code keeps producing equivalent runtime behavior.

        @Deprecated(forRemoval = true, since = "2.0.0")
        private LongTermMemory longTermMemory;

        @Deprecated(forRemoval = true, since = "2.0.0")
        private LongTermMemoryMode longTermMemoryMode = LongTermMemoryMode.BOTH;

        @Deprecated(forRemoval = true, since = "2.0.0")
        private boolean longTermMemoryAsyncRecord = false;

        @Deprecated(forRemoval = true, since = "2.0.0")
        private final Set<Knowledge> knowledgeBases = new LinkedHashSet<>();

        @Deprecated(forRemoval = true, since = "2.0.0")
        private RAGMode ragMode = RAGMode.GENERIC;

        @Deprecated(forRemoval = true, since = "2.0.0")
        private RetrieveConfig retrieveConfig =
                RetrieveConfig.builder().limit(5).scoreThreshold(0.5).build();

        @Deprecated(forRemoval = true, since = "2.0.0")
        private SkillBox skillBox;

        // ==================== 2.0 skill repository entry ====================
        // The 2.0 way to mount skills: hand the agent one or more
        // {@link AgentSkillRepository} instances. {@link #build()} installs a
        // {@link DynamicSkillMiddleware} that rebuilds the skill prompt on every call,
        // letting per-user namespaced repositories swap content under the same skill name.

        private final List<AgentSkillRepository> skillRepositories = new ArrayList<>();
        private SkillFilter skillFilter;
        private boolean dynamicSkillsEnabled = true;

        /** Computes the per-request grant set; null = no trimming (ALLOW_ALL at call entry). */
        private CapabilityResolver capabilityResolver;

        /**
         * When true, {@link DynamicSkillMiddleware} toggles the prompt provider's code-execution
         * block (per-skill {@code <files-root>} listing + instructions). Off by default —
         * enabling it without also wiring a shell-like tool will produce a prompt that asks the
         * model to do things it cannot.
         */
        private boolean skillCodeExecutionEnabled = false;

        /**
         * Stable working directory passed to {@link DynamicSkillMiddleware}. {@code null} means
         * the middleware will mkdtemp one on first reload and reuse it for the agent's lifetime.
         */
        private Path skillWorkDir;

        private Builder() {}

        /**
         * Copies configuration without sharing mutable registration collections. Configured model,
         * tool, middleware and storage instances retain their application-managed lifetimes.
         * Configure the source before sharing it; concurrent setter calls are not supported.
         */
        public synchronized Builder copy() {
            Builder copy = new Builder();
            copy.journalEnabled = this.journalEnabled;
            copy.threadJournalStore = this.threadJournalStore;
            copy.journalAgentId = this.journalAgentId;
            copy.name = this.name;
            copy.agentId = this.agentId;
            copy.description = this.description;
            copy.sysPrompt = this.sysPrompt;
            copy.model = this.model;
            copy.modelIdentity = this.modelIdentity;
            copy.toolkit = this.toolkit;
            copy.maxIters = this.maxIters;
            copy.modelExecutionConfig = this.modelExecutionConfig;
            copy.toolExecutionConfig = this.toolExecutionConfig;
            copy.generateOptions = this.generateOptions;
            copy.capabilityResolver = this.capabilityResolver;
            copy.validateStructuredOutput = this.validateStructuredOutput;
            copy.modelRequestPreparer = this.modelRequestPreparer;
            copy.actionObserver = this.actionObserver;
            copy.enableMetaTool = this.enableMetaTool;
            copy.taskListEnabled = this.taskListEnabled;
            copy.taskRequirementsEnabled = this.taskRequirementsEnabled;
            copy.toolExecutionContext = this.toolExecutionContext;
            copy.enablePendingToolRecovery = this.enablePendingToolRecovery;
            copy.maxIncompleteTaskContinuations = this.maxIncompleteTaskContinuations;
            copy.permissionContext = this.permissionContext;
            copy.flatMaxRetries = this.flatMaxRetries;
            copy.flatFallbackModel = this.flatFallbackModel;
            copy.flatFailoverListener = this.flatFailoverListener;
            copy.flatStopOnReject = this.flatStopOnReject;
            copy.stateStore = this.stateStore;
            copy.conflictPolicy = this.conflictPolicy;
            copy.defaultSessionId = this.defaultSessionId;
            copy.longTermMemory = this.longTermMemory;
            copy.longTermMemoryMode = this.longTermMemoryMode;
            copy.longTermMemoryAsyncRecord = this.longTermMemoryAsyncRecord;
            copy.ragMode = this.ragMode;
            copy.retrieveConfig = this.retrieveConfig;
            copy.skillBox = this.skillBox;
            copy.skillFilter = this.skillFilter;
            copy.dynamicSkillsEnabled = this.dynamicSkillsEnabled;
            copy.skillCodeExecutionEnabled = this.skillCodeExecutionEnabled;
            copy.skillWorkDir = this.skillWorkDir;
            copy.hooks.addAll(this.hooks);
            copy.middlewares.addAll(this.middlewares);
            copy.knowledgeBases.addAll(this.knowledgeBases);
            copy.skillRepositories.addAll(this.skillRepositories);
            return copy;
        }

        /**
         * Sets the name for this agent.
         *
         * @param name The agent name, must not be null
         * @return This builder instance for method chaining
         */
        public Builder name(String name) {
            this.name = name;
            return this;
        }

        /**
         * Sets the agent id (trimmed; null/blank falls back to a generated UUID). Format contract:
         * {@link AgentBase#normalizeAgentId(String)}, validated at {@code build()} time.
         * Framework internals key off it.
         *
         * <p>You normally do not need to set this: unless you need a specific, externally known
         * id for the agent (e.g. to keep a stable identity — state, tracing, routing — across
         * restarts), leave it unset and the framework generates a unique random UUID for you.
         * If you do set it, uniqueness is your responsibility — it is not enforced or checked
         * by the framework, so keep the id unique among live agents at all times; duplicates
         * can collide in state storage, filesystem namespaces, and message routing.
         *
         * @param agentId The agent id
         * @return This builder instance for method chaining
         */
        public Builder agentId(String agentId) {
            this.agentId = agentId;
            return this;
        }

        public Builder description(String description) {
            this.description = description;
            return this;
        }

        /** @deprecated No longer enforced; per-session serialization handles concurrency. */
        @Deprecated
        public Builder checkRunning(boolean checkRunning) {
            return this;
        }

        /**
         * Sets the system prompt for this agent.
         *
         * @param sysPrompt The system prompt, can be null or empty
         * @return This builder instance for method chaining
         */
        public Builder sysPrompt(String sysPrompt) {
            this.sysPrompt = sysPrompt;
            return this;
        }

        /**
         * Sets the language model for this agent. This overload and {@link #model(String)} are
         * two forms of one configuration slot: the last setter wins, and this call clears any
         * previously configured identity string.
         *
         * @param model The language model to use for reasoning, must not be null
         * @return This builder instance for method chaining
         */
        public Builder model(Model model) {
            this.model = model;
            this.modelIdentity = null;
            return this;
        }

        /**
         * Sets the model by identity string, held as a lazy reference and resolved through
         * {@link ModelRegistry} once at run entry, off the subscriber's thread (boundedElastic)
         * — reference-style usage: after registering models/contexts in the registry, the agent
         * refers to them by string, and registry re-registrations apply to runs that start
         * afterwards. Accepted forms: the composite {@code contextId@modelId} (e.g. {@code
         * mytokenplan01@dashscope:qwen-plus}), a registered instance id, a bare modelId, or a
         * factory-matched string; an unresolvable identity fails the run at entry with {@link
         * IllegalArgumentException} instead of silently falling back. This
         * overload and {@link #model(Model)} are two forms of one configuration slot: the
         * last setter wins, and this call clears any previously configured instance. Per-call
         * selection pins an instance on the context ({@code ctx.put(Model.class, ...)}),
         * which outranks both forms; middleware may likewise replace the effective model
         * mid-run through that same typed slot — see {@link #getModel(RuntimeContext)}.
         *
         * @param modelIdentity a registry-resolvable identity string
         * @return this builder
         */
        public Builder model(String modelIdentity) {
            this.modelIdentity = modelIdentity;
            this.model = null;
            return this;
        }

        /**
         * Sets the toolkit containing available tools for this agent.
         *
         * <p>The registry is copied at build time before hook/meta tools are registered.
         * Existing tool instances are shared by reference and must support concurrent use.
         *
         * @param toolkit The toolkit with available tools, must not be null
         * @return This builder instance for method chaining
         */
        public Builder toolkit(Toolkit toolkit) {
            this.toolkit = toolkit;
            return this;
        }

        /**
         * Sets the maximum number of reasoning-acting iterations.
         *
         * @param maxIters Maximum iterations, must be positive
         * @return This builder instance for method chaining
         */
        public Builder maxIters(int maxIters) {
            this.maxIters = maxIters;
            return this;
        }

        /**
         * Adds a hook for monitoring and intercepting agent execution events.
         *
         * <p>Hooks can observe or modify events during reasoning, acting, and other phases.
         * Multiple hooks can be added and will be executed in priority order (lower priority
         * values execute first).
         *
         * @param hook The hook to add, must not be null
         * @return This builder instance for method chaining
         * @see Hook
         * @see Hook#tools()
         */
        public Builder hook(Hook hook) {
            this.hooks.add(hook);
            return this;
        }

        /**
         * Adds multiple hooks for monitoring and intercepting agent execution events.
         *
         * <p>Hooks can observe or modify events during reasoning, acting, and other phases.
         * All hooks will be executed in priority order (lower priority values execute first).
         *
         * @param hooks The list of hooks to add, must not be null
         * @return This builder instance for method chaining
         * @see Hook
         * @see Hook#tools()
         */
        public Builder hooks(List<Hook> hooks) {
            this.hooks.addAll(hooks);
            return this;
        }

        /**
         * Adds a middleware for intercepting agent execution.
         *
         * @param middleware the middleware to add
         * @return this builder instance for method chaining
         */
        public Builder middleware(MiddlewareBase middleware) {
            this.middlewares.add(middleware);
            return this;
        }

        /**
         * Adds multiple middlewares for intercepting agent execution.
         *
         * @param middlewares the list of middlewares to add
         * @return this builder instance for method chaining
         */
        public Builder middlewares(List<? extends MiddlewareBase> middlewares) {
            this.middlewares.addAll(middlewares);
            return this;
        }

        /**
         * Enables or disables the meta-tool functionality.
         *
         * <p>When enabled, the toolkit will automatically register a meta-tool that provides
         * information about available tools to the agent. This can help the agent understand
         * what tools are available without relying solely on the system prompt.
         *
         * @param enableMetaTool true to enable meta-tool, false to disable
         * @return This builder instance for method chaining
         */
        public Builder enableMetaTool(boolean enableMetaTool) {
            this.enableMetaTool = enableMetaTool;
            return this;
        }

        /**
         * Enables the built-in task-list capability ({@code todo_write} tool + per-turn reminder).
         *
         * <p>Equivalent to {@link #enableTaskList(boolean) enableTaskList(true)}.
         *
         * @return this builder for chaining
         */
        public Builder enableTaskList() {
            return enableTaskList(true);
        }

        /**
         * Enables or disables the built-in task-list capability.
         *
         * <p>When enabled, {@link #build()} registers a {@code todo_write} tool (operating on
         * {@link io.agentscope.core.state.AgentState#getTasksContext()} with full-list-replace
         * semantics) and a {@link TaskReminderMiddleware} that
         * re-surfaces the current list before every reasoning step. Default OFF.
         *
         * @param enabled true to enable the task list
         * @return this builder for chaining
         */
        public Builder enableTaskList(boolean enabled) {
            this.taskListEnabled = enabled;
            return this;
        }

        /**
         * Sets the maximum number of automatic continuation nudges allowed within a single call
         * when {@link #enableTaskList(boolean)} is active and the model stops with text only while
         * unfinished tasks remain ({@code 0} disables the guard; consecutive nudges without an
         * intervening tool execution are always capped at {@code 1}).
         *
         * @param maxContinuations maximum nudges per call ({@code >= 0})
         * @return this builder for chaining
         */
        public Builder maxIncompleteTaskContinuations(int maxContinuations) {
            if (maxContinuations < 0) {
                throw new IllegalArgumentException(
                        "maxIncompleteTaskContinuations must be >= 0, got: " + maxContinuations);
            }
            this.maxIncompleteTaskContinuations = maxContinuations;
            return this;
        }

        /**
         * Enables or disables automatic recovery from orphaned pending tool calls.
         *
         * <p>When enabled, the agent automatically detects orphaned pending tool calls and
         * patches them with synthetic error results before processing new input. This prevents
         * {@link IllegalStateException} when tool execution fails, times out, or is interrupted.
         *
         * <p>Disable this if you prefer to handle pending tool calls manually, for example
         * through HITL (Human-in-the-loop) mechanisms or custom error handling strategies.
         *
         * @param enable true to enable auto-recovery, false to disable
         * @return This builder instance for method chaining
         */
        public Builder enablePendingToolRecovery(boolean enable) {
            this.enablePendingToolRecovery = enable;
            return this;
        }

        /**
         * Sets the execution configuration for model API calls.
         *
         * <p>This configuration controls timeout, retry behavior, and backoff strategy for
         * model requests during the reasoning phase. If not set, the agent will use the
         * model's default execution configuration.
         *
         * @param modelExecutionConfig The execution configuration for model calls, can be null
         * @return This builder instance for method chaining
         * @see ExecutionConfig
         */
        public Builder modelExecutionConfig(ExecutionConfig modelExecutionConfig) {
            this.modelExecutionConfig = modelExecutionConfig;
            return this;
        }

        /**
         * Sets the execution configuration for tool executions.
         *
         * <p>This configuration controls timeout, retry behavior, and backoff strategy for
         * tool calls during the acting phase. If not set, the toolkit will use its default
         * execution configuration.
         *
         * @param toolExecutionConfig The execution configuration for tool calls, can be null
         * @return This builder instance for method chaining
         * @see ExecutionConfig
         */
        public Builder toolExecutionConfig(ExecutionConfig toolExecutionConfig) {
            this.toolExecutionConfig = toolExecutionConfig;
            return this;
        }

        /**
         * Sets the generation options for model API calls.
         *
         * <p>This configuration controls LLM generation parameters such as temperature, topP,
         * maxTokens, frequencyPenalty, presencePenalty, etc. These options are passed to the
         * model during the reasoning phase.
         *
         * <p><b>Example usage:</b>
         * <pre>{@code
         * ReActAgent agent = ReActAgent.builder()
         *     .name("assistant")
         *     .model(model)
         *     .generateOptions(GenerateOptions.builder()
         *         .temperature(0.7)
         *         .topP(0.9)
         *         .maxTokens(1000)
         *         .build())
         *     .build();
         * }</pre>
         *
         * <p><b>Note:</b> If both generateOptions and modelExecutionConfig are set,
         * the modelExecutionConfig's executionConfig will be merged into the generateOptions,
         * with modelExecutionConfig taking precedence for execution settings.
         *
         * @param generateOptions The generation options for model calls, can be null
         * @return This builder instance for method chaining
         * @see GenerateOptions
         */
        public Builder generateOptions(GenerateOptions generateOptions) {
            this.generateOptions = generateOptions;
            return this;
        }

        /**
         * Controls whether native structured-output responses are validated against the requested
         * JSON Schema after the model returns. Enabled by default. When disabled, the agent still
         * requires valid JSON and still attaches the parsed payload as structured data, but it
         * trusts the provider to enforce schema conformance.
         *
         * @param validateStructuredOutput whether to validate native structured output
         * @return This builder instance for method chaining
         */
        public Builder validateStructuredOutput(boolean validateStructuredOutput) {
            this.validateStructuredOutput = validateStructuredOutput;
            return this;
        }

        /**
         * Sets the tool execution context for this agent.
         *
         * @param toolExecutionContext The tool execution context
         * @return This builder instance for method chaining
         * @deprecated Use {@link RuntimeContext} with {@code agent.call(msg, runtimeContext)}
         *     or register POJOs directly via {@code RuntimeContext.builder().put(Type, value)}.
         */
        @Deprecated
        public Builder toolExecutionContext(ToolExecutionContext toolExecutionContext) {
            this.toolExecutionContext = toolExecutionContext;
            return this;
        }

        /**
         * Sets the {@link AgentStateStore} backing automatic AgentState load (at construction) and save
         * (after every successful {@code call()} and on graceful shutdown). When {@code null}, the
         * agent runs purely in-memory and persistence is a no-op.
         */
        public Builder stateStore(AgentStateStore stateStore) {
            this.stateStore = stateStore;
            return this;
        }

        /**
         * Sets the policy applied when an optimistic-concurrency save of {@code agent_state}
         * conflicts with another writer's update. Defaults to {@link ConflictPolicy#OVERWRITE}.
         * Prefer {@link ConflictPolicy#FAIL} when a distributed session turn gate is enabled.
         */
        public Builder conflictPolicy(ConflictPolicy conflictPolicy) {
            this.conflictPolicy = conflictPolicy;
            return this;
        }

        /**
         * Sets the builder-time fallback {@code sessionId} used to persist {@code agent_state}
         * when a call does not supply a {@code sessionId} on its {@link RuntimeContext}. Defaults
         * to the agent name when unset. Per-call routing is via {@code RuntimeContext.sessionId};
         * this is only the bootstrap / single-tenant default.
         */
        public Builder defaultSessionId(String sessionId) {
            this.defaultSessionId = sessionId;
            return this;
        }

        /**
         * Sets the model-call retry budget (max attempts including the first try). Defaults to
         * {@link ModelConfig#DEFAULT_MAX_RETRIES} when unset.
         */
        public Builder maxRetries(int maxRetries) {
            if (maxRetries <= 0) {
                throw new IllegalArgumentException("maxRetries must be > 0: " + maxRetries);
            }
            this.flatMaxRetries = maxRetries;
            return this;
        }

        /**
         * Sets the fallback model invoked after the primary model exhausts its retry budget.
         * Pass {@code null} to explicitly clear (no fallback).
         */
        public Builder fallbackModel(Model fallbackModel) {
            this.flatFallbackModel = fallbackModel;
            return this;
        }

        /**
         * Convenience overload that resolves {@code modelId} via
         * {@link ModelRegistry#resolve(String)} (a modelInstanceId or
         * {@code provider:model} pattern like {@code openai:gpt-5.5}, {@code dashscope:qwen-max}).
         *
         *
         * @throws IllegalArgumentException if the id cannot be resolved
         */
        public Builder fallbackModel(String modelId) {
            this.flatFallbackModel = ModelRegistry.resolve(modelId);
            return this;
        }

        /**
         * Sets the listener notified when the fallback model takes over from a failed primary
         * model. Pass {@code null} to explicitly clear (no notification).
         *
         * @see FailoverListener for the threading and failure contract
         */
        public Builder failoverListener(FailoverListener failoverListener) {
            this.flatFailoverListener = failoverListener;
            return this;
        }

        /**
         * Controls whether a permission rejection of any tool call terminates the reasoning loop
         * (instead of feeding the rejection back into the next reasoning round). Defaults to
         * {@link ReactConfig#DEFAULT_STOP_ON_REJECT}.
         */
        public Builder stopOnReject(boolean stopOnReject) {
            this.flatStopOnReject = stopOnReject;
            return this;
        }

        /**
         * Sets the {@link PermissionContextState} consulted by the {@link PermissionEngine} during
         * tool execution.
         *
         * <p>A non-null context replaces the slot's persisted context the first time this agent
         * activates that slot. Passing {@code null} leaves an existing slot untouched. To preserve
         * runtime permission state across a rebuild, read the old context from {@link
         * #getAgentState(String, String)} and construct the new context from it.
         */
        public Builder permissionContext(PermissionContextState permissionContext) {
            this.permissionContext = permissionContext;
            return this;
        }

        // ==================== 1.x legacy compatibility setters ====================
        // The setters below are deprecated since 2.0 and will be removed in the next minor.
        // Each one captures a value used later by configureXxx() during build(), wiring the
        // corresponding legacy hook(s) and/or tool(s) into the agent so 1.x user code keeps
        // producing equivalent runtime behavior. Internal references use legacy.* packages.

        /**
         * @deprecated since 2.0.0. Long-term memory is being redesigned around the upcoming reme
         *     base class. Hooks added through this path still work.
         */
        @Deprecated(forRemoval = true, since = "2.0.0")
        public Builder longTermMemory(LongTermMemory longTermMemory) {
            this.longTermMemory = longTermMemory;
            return this;
        }

        /**
         * @deprecated since 2.0.0. See {@link #longTermMemory}.
         */
        @Deprecated(forRemoval = true, since = "2.0.0")
        public Builder longTermMemoryMode(LongTermMemoryMode mode) {
            this.longTermMemoryMode = mode;
            return this;
        }

        /**
         * @deprecated since 2.0.0. See {@link #longTermMemory}.
         */
        @Deprecated(forRemoval = true, since = "2.0.0")
        public Builder longTermMemoryAsyncRecord(boolean asyncRecord) {
            this.longTermMemoryAsyncRecord = asyncRecord;
            return this;
        }

        /**
         * @deprecated since 2.0.0. RAG is being redesigned; legacy adapters remain functional.
         */
        @Deprecated(forRemoval = true, since = "2.0.0")
        public Builder knowledge(Knowledge knowledge) {
            if (knowledge != null) {
                this.knowledgeBases.add(knowledge);
            }
            return this;
        }

        /**
         * @deprecated since 2.0.0. See {@link #knowledge}.
         */
        @Deprecated(forRemoval = true, since = "2.0.0")
        public Builder knowledges(List<Knowledge> knowledges) {
            if (knowledges != null) {
                this.knowledgeBases.addAll(knowledges);
            }
            return this;
        }

        /**
         * @deprecated since 2.0.0. See {@link #knowledge}.
         */
        @Deprecated(forRemoval = true, since = "2.0.0")
        public Builder ragMode(RAGMode mode) {
            if (mode != null) {
                this.ragMode = mode;
            }
            return this;
        }

        /**
         * @deprecated since 2.0.0. See {@link #knowledge}.
         */
        @Deprecated(forRemoval = true, since = "2.0.0")
        public Builder retrieveConfig(RetrieveConfig config) {
            if (config != null) {
                this.retrieveConfig = config;
            }
            return this;
        }

        /**
         * @deprecated since 2.0.0. Skills now flow through {@link #skillRepository} /
         *     {@link #skillRepositories}; legacy {@link io.agentscope.core.skill.SkillBox}
         *     instances are still accepted for source compatibility, but combining a
         *     {@code skillBox(...)} with {@code skillRepository(...)} is untested — new code
         *     should prefer {@link #skillRepository(AgentSkillRepository)}.
         */
        @Deprecated(since = "2.0.0")
        public Builder skillBox(SkillBox skillBox) {
            this.skillBox = skillBox;
            return this;
        }

        /**
         * Adds a single {@link AgentSkillRepository} to the layered skill stack. Multiple calls
         * append in order from low to high priority — when two repositories expose a skill with
         * the same {@link io.agentscope.core.skill.AgentSkill#getName()}, the later (higher
         * priority) entry wins.
         *
         * <p>If at least one repository is registered and dynamic skills remain enabled
         * (see {@link #dynamicSkillsEnabled(boolean)}), {@link #build()} attaches a
         * {@link DynamicSkillMiddleware} that rebuilds the skill prompt on every {@code call()}.
         */
        public Builder skillRepository(AgentSkillRepository repo) {
            if (repo != null) {
                this.skillRepositories.add(repo);
            }
            return this;
        }

        /**
         * Replaces the current repository list with the supplied collection. {@code null}
         * entries are dropped silently; passing {@code null} clears the list.
         */
        public Builder skillRepositories(List<AgentSkillRepository> repos) {
            this.skillRepositories.clear();
            if (repos != null) {
                for (AgentSkillRepository r : repos) {
                    if (r != null) {
                        this.skillRepositories.add(r);
                    }
                }
            }
            return this;
        }

        /**
         * Builder-time {@link SkillFilter} stored on the built agent (see
         * {@code getSkillFilter()}) and applied by the auto-installed
         * {@link DynamicSkillMiddleware} as its baseline. Defaults to
         * {@link SkillFilter#all()} when unset.
         */
        public Builder skillFilter(SkillFilter filter) {
            this.skillFilter = filter;
            return this;
        }

        /**
         * Toggles automatic installation of {@link DynamicSkillMiddleware}. Set to {@code false}
         * when an external orchestrator (e.g. {@code HarnessAgent}) wants to attach its own
         * subclass of {@link DynamicSkillMiddleware} or fall back to a static
         * {@link io.agentscope.core.skill.SkillBox}. Defaults to {@code true}.
         */
        public Builder dynamicSkillsEnabled(boolean enabled) {
            this.dynamicSkillsEnabled = enabled;
            return this;
        }

        /**
         * Registers a capability resolver: run once per call entry; the resolved {@link
         * io.agentscope.core.agent.CapabilitySurface} is carried on the {@link
         * RuntimeContext} for the whole call chain. Sub-agents without their own
         * resolver reuse the parent surface instance.
         *
         * <p>Only an all-null surface skips trimming; any explicit dimension makes the surface
         * a complete grant enumeration (unset dimensions contribute no grants).
         *
         * <p>The rc is request-scoped: never share one instance across concurrent calls.
         */
        public Builder capabilityResolver(CapabilityResolver resolver) {
            this.capabilityResolver = resolver;
            return this;
        }

        /**
         * Enables the code-execution prompt block emitted by
         * {@link io.agentscope.core.skill.AgentSkillPromptProvider}. When on:
         * <ul>
         *   <li>If every visible skill has an on-disk origin directory (e.g. produced by
         *       {@link io.agentscope.core.skill.repository.FileSystemSkillRepository}), each
         *       {@code <skill>} entry includes a {@code <files-root>} child with the absolute
         *       path so the LLM can shell-execute scripts directly;</li>
         *   <li>Otherwise the prompt falls back to a single {@code uploadDir} root.</li>
         * </ul>
         *
         * <p>Only flip this on when the agent's toolkit has a shell-like tool wired in —
         * otherwise the prompt will ask the model to do things it cannot. Defaults to {@code false}.
         */
        public Builder skillCodeExecutionEnabled(boolean enabled) {
            this.skillCodeExecutionEnabled = enabled;
            return this;
        }

        /**
         * Sets a stable working directory for skill materialisation, stored on the built agent
         * (see {@code getSkillWorkDir()}) and caller-managed for its whole lifecycle. When
         * {@code null} (the default), consumers materialise under a framework-allocated
         * anonymous temp root that the framework never deletes.
         */
        public Builder skillWorkDir(Path dir) {
            this.skillWorkDir = dir;
            return this;
        }

        /**
         * Returns a new {@link Builder} pre-populated with the given agent's observable
         * configuration: name, description, system prompt, model, maxIters, generateOptions, and
         * a defensive copy of the toolkit.
         *
         * <p>Use to derive a related agent without re-specifying every field.
         */
        public static Builder fromAgent(ReActAgent agent) {
            Builder b = new Builder();
            b.name = agent.getName();
            b.description = agent.getDescription();
            b.sysPrompt = agent.getSysPrompt();
            b.model = agent.getModel();
            b.modelIdentity = agent.getModelIdentity();
            b.maxIters = agent.getMaxIters();
            b.generateOptions = agent.getGenerateOptions();
            ModelConfig srcModelConfig = agent.getModelConfig();
            if (srcModelConfig != null) {
                b.flatMaxRetries = srcModelConfig.maxRetries();
                b.flatFallbackModel = srcModelConfig.fallbackModel();
                b.flatFailoverListener = srcModelConfig.failoverListener();
            }
            b.toolkit = agent.getToolkit().copy();
            return b;
        }

        // ==================== 1.x legacy configureXxx helpers ====================
        // Ported verbatim from 1.x ReActAgent.Builder (origin/1.x ReActAgent.java:1762-1925),
        // with two adjustments for 2.0:
        //   1) all legacy classes are referenced through the io.agentscope.core.legacy.* packages;
        //   2) configureLongTermMemory's static hook receives an AgentStateMemoryView that lazily
        //      reads AgentState.context via a `selfRef` shared with build().

        /**
         * Configures long-term memory based on the selected mode.
         *
         * <p>AGENT_CONTROL registers memory tools for the agent to call. STATIC_CONTROL adds
         * a {@link StaticLongTermMemoryHook} that retrieves /
         * records memory automatically. BOTH combines them. The hook reads context lazily from
         * {@code selfRef.get().getAgentState()} so it tolerates being constructed before the
         * agent itself exists.
         */
        @SuppressWarnings("deprecation")
        private void configureLongTermMemory(
                Toolkit agentToolkit, AtomicReference<ReActAgent> selfRef) {
            if (longTermMemoryMode == LongTermMemoryMode.AGENT_CONTROL
                    || longTermMemoryMode == LongTermMemoryMode.BOTH) {
                agentToolkit.registerTool(new LongTermMemoryTools(longTermMemory));
            }
            if (longTermMemoryMode == LongTermMemoryMode.STATIC_CONTROL
                    || longTermMemoryMode == LongTermMemoryMode.BOTH) {
                Memory contextView =
                        new AgentStateMemoryView(
                                () -> {
                                    ReActAgent a = selfRef.get();
                                    return a == null ? null : a.getAgentState();
                                });
                hooks.add(
                        new StaticLongTermMemoryHook(
                                longTermMemory, contextView, longTermMemoryAsyncRecord));
            }
        }

        /**
         * Configures RAG (Retrieval-Augmented Generation) based on the selected mode.
         */
        @SuppressWarnings("deprecation")
        private void configureRAG(Toolkit agentToolkit) {
            Knowledge aggregatedKnowledge =
                    knowledgeBases.size() == 1
                            ? knowledgeBases.iterator().next()
                            : buildAggregatedKnowledge();

            switch (ragMode) {
                case GENERIC -> hooks.add(new GenericRAGHook(aggregatedKnowledge, retrieveConfig));
                case AGENTIC ->
                        agentToolkit.registerTool(
                                new KnowledgeRetrievalTools(aggregatedKnowledge, retrieveConfig));
                case NONE -> {
                    // intentionally no-op
                }
            }
        }

        @SuppressWarnings("deprecation")
        private Knowledge buildAggregatedKnowledge() {
            return new Knowledge() {
                @Override
                public Mono<Void> addDocuments(List<Document> documents) {
                    return reactor.core.publisher.Flux.fromIterable(knowledgeBases)
                            .flatMap(kb -> kb.addDocuments(documents))
                            .then();
                }

                @Override
                public Mono<List<Document>> retrieve(String query, RetrieveConfig config) {
                    return reactor.core.publisher.Flux.fromIterable(knowledgeBases)
                            .flatMap(kb -> kb.retrieve(query, config))
                            .collectList()
                            .map(this::mergeAndSortResults);
                }

                private List<Document> mergeAndSortResults(List<List<Document>> allResults) {
                    return allResults.stream()
                            .flatMap(List::stream)
                            .collect(
                                    Collectors.toMap(
                                            Document::getId,
                                            d -> d,
                                            (d1, d2) ->
                                                    d1.getScore() != null
                                                                    && d2.getScore() != null
                                                                    && d1.getScore() > d2.getScore()
                                                            ? d1
                                                            : d2))
                            .values()
                            .stream()
                            .sorted(
                                    Comparator.comparing(
                                            Document::getScore,
                                            Comparator.nullsLast(Comparator.reverseOrder())))
                            .limit(retrieveConfig.getLimit())
                            .toList();
                }
            };
        }

        /**
         * Registers the built-in task-list tool ({@code todo_write}) and a per-turn reminder
         * middleware. Opt-in via {@link #enableTaskList()}.
         */
        private void configureTodoTools(Toolkit agentToolkit) {
            if (taskListEnabled) agentToolkit.registerTool(new TodoTools());
            if (taskRequirementsEnabled) agentToolkit.registerTool(new RequirementTools());
            middlewares.add(new TaskReminderMiddleware(taskListEnabled, taskRequirementsEnabled));
        }

        /**
         * Configures SkillBox by binding the toolkit, registering the skill-load tool, uploading
         * skill files when auto-upload is enabled, and adding the SkillHook to the chain.
         */
        @SuppressWarnings("deprecation")
        private Hook configureSkillBox(Toolkit agentToolkit) {
            SkillBox skillBox = this.skillBox.copyForToolkit(agentToolkit);
            skillBox.registerSkillLoadTool();
            if (skillBox.isAutoUploadSkill()) {
                skillBox.uploadSkillFiles();
            }
            return new SkillHook(skillBox);
        }

        /**
         * Builds and returns a new ReActAgent instance with the configured settings.
         *
         * @return A new ReActAgent instance
         * @throws IllegalArgumentException if required parameters are missing or invalid
         */
        public ReActAgent build() {
            return copy().buildInstance();
        }

        private ReActAgent buildInstance() {
            // Isolate registrations added by this agent while sharing existing tool instances.
            // Request-specific visibility is composed at execution time, without copying.
            Toolkit agentToolkit = this.toolkit.copy();

            registerToolsFromHooks(agentToolkit);

            if (enableMetaTool) {
                agentToolkit.registerMetaTool();
            }

            // 1.x legacy compat: shared selfRef gives the long-term-memory hook (constructed
            // pre-agent) a way to resolve AgentState.context lazily once the agent exists.
            AtomicReference<ReActAgent> selfRef = new AtomicReference<>();

            if (longTermMemory != null) {
                configureLongTermMemory(agentToolkit, selfRef);
            }
            if (!knowledgeBases.isEmpty()) {
                configureRAG(agentToolkit);
            }
            if (taskListEnabled || taskRequirementsEnabled) {
                configureTodoTools(agentToolkit);
            }
            Hook skillHook = skillBox != null ? configureSkillBox(agentToolkit) : null;
            if (!skillRepositories.isEmpty() && dynamicSkillsEnabled) {
                middlewares.add(
                        new DynamicSkillMiddleware(
                                List.copyOf(skillRepositories), skillCodeExecutionEnabled));
            }

            // skillRepositories with dynamic skills disabled renders no per-call skill prompt
            // at all: a resolver here would trim nothing while appearing active. Fail the
            // build explicitly — an authorization setting must never silently degrade. The
            // skillBox(...) path is exempt: its SkillHook trims the injected prompt per call
            // via the capability surface carried on the RuntimeContext.
            if (capabilityResolver != null
                    && !skillRepositories.isEmpty()
                    && !dynamicSkillsEnabled) {
                throw new IllegalStateException(
                        "capabilityResolver cannot be combined with"
                                + " dynamicSkillsEnabled=false: with the dynamic skill"
                                + " middleware disabled there is no per-call skill prompt the"
                                + " resolver could trim. Use skillRepositories(...) with the"
                                + " dynamic skill path (default) for per-call skill trimming.");
            }

            // List.sort is stable: middlewares with equal order retain their registration order.
            middlewares.sort(Comparator.comparingInt(MiddlewareBase::order).reversed());

            if (skillHook != null) {
                hooks.add(skillHook);
            }
            try {
                ReActAgent agent = new ReActAgent(this, agentToolkit);
                selfRef.set(agent);
                return agent;
            } finally {
                // Generated hooks belong only to this agent, not subsequent builder uses.
                if (skillHook != null) {
                    hooks.remove(skillHook);
                }
            }
        }

        /**
         * Registers tool objects declared by hooks ({@link Hook#tools()}) on the agent toolkit.
         *
         * <p>The agent owns a build-time registry copy, so hook-supplied registrations cannot
         * overwrite tools in other agents built from the same source toolkit.
         */
        private void registerToolsFromHooks(Toolkit agentToolkit) {
            for (Hook hook : hooks) {
                List<Object> toolObjects = hook.tools();
                if (toolObjects == null || toolObjects.isEmpty()) {
                    continue;
                }
                for (Object toolObject : toolObjects) {
                    if (toolObject != null) {
                        agentToolkit.registerTool(toolObject);
                    }
                }
            }
        }
    }
}
