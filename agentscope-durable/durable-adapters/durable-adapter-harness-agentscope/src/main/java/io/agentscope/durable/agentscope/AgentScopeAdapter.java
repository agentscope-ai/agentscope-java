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

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.AgentExecutionHost;
import io.agentscope.core.agent.RunOutcome;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.journal.JournalEvent;
import io.agentscope.core.journal.JournalProjection;
import io.agentscope.core.journal.ModelCallPolicy;
import io.agentscope.core.journal.ModelInvocation;
import io.agentscope.core.journal.ThreadInteractions;
import io.agentscope.core.journal.ThreadJournal;
import io.agentscope.core.journal.ThreadJournalStore;
import io.agentscope.core.journal.ThreadRecovery;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolCallState;
import io.agentscope.core.message.ToolExecutionDetails;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultMessage;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.core.util.MessageUtils;
import io.agentscope.durable.DelegationExecutor;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableMessages;
import io.agentscope.durable.DurableMessages.ToolResponse;
import io.agentscope.durable.DurableProtocol;
import io.agentscope.durable.DurableRuntime.HarnessBundle;
import io.agentscope.durable.DurableRuntime.HarnessModule;
import io.agentscope.durable.DurableRuntime.Registration;
import io.agentscope.durable.DurableTypes.Commit;
import io.agentscope.durable.DurableTypes.EventInput;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.JournalAppend;
import io.agentscope.durable.DurableTypes.LiveEventInput;
import io.agentscope.durable.DurableTypes.Signal;
import io.agentscope.durable.DurableTypes.ThreadBinding;
import io.agentscope.durable.DurableTypes.ThreadSpec;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.WaitCondition;
import io.agentscope.durable.HarnessAdapter;
import io.agentscope.durable.HarnessContext;
import io.agentscope.durable.ModelExecutions;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.ToolBinding;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.durable.codec.agentscope.AgentScopeCheckpointCodec;
import io.agentscope.durable.codec.agentscope.DurableEventSchemas;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.middleware.MemoryFlushMiddleware;
import io.agentscope.harness.agent.subagent.AsyncSubagent;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import reactor.core.publisher.Flux;

/**
 * Embeds the native AgentScope loop. Factories return a fresh Agent builder; the adapter installs
 * invocation-scoped persistence before building the Agent. Routed tools pass native permission checks before dispatch.
 * Their schemas can come from a frozen binding or a registered Toolkit tool.
 */
public final class AgentScopeAdapter implements HarnessAdapter {

    public record Binding(
            ThreadSpec definition, RuntimeContext context, DurableWorkspaceStore workspace) {}

    private record InvocationBinding(Binding binding, ThreadJournalStore journalStore) {}

    private record ModelBudget(HarnessContext owner) implements ModelCallPolicy {
        @Override
        public void beforeCall(String callId, String model, RuntimeContext context) {
            owner.checkModelBudget();
        }

        @Override
        public boolean hasAfterCall() {
            return false;
        }

        @Override
        public void afterCall(
                String callId,
                String model,
                String status,
                ChatUsage usage,
                RuntimeContext context) {
            // Accounting comes from the committed journal, including incomplete attempts.
        }
    }

    private interface NativeAgent extends AutoCloseable {
        Toolkit toolkit();

        ThreadJournal log(RuntimeContext context);

        ToolResultBlock replay(ToolUseBlock call, RuntimeContext context);

        Flux<AgentEvent> stream(List<Msg> input, RuntimeContext context);

        @Override
        void close();
    }

    private static ToolResultBlock replayNative(
            Toolkit toolkit, Agent agent, ToolUseBlock call, RuntimeContext context) {
        if (toolkit.getTool(call.getName()) == null || toolkit.isExternalTool(call.getName())) {
            return null;
        }
        return toolkit.callTool(
                        ToolCallParam.builder()
                                .toolUseBlock(call)
                                .input(call.getInput())
                                .agent(agent)
                                .runtimeContext(context)
                                .propagateErrors(true)
                                .build())
                .map(result -> result.withState(result.completedState()))
                .block();
    }

    @Override
    public boolean supportsDelegationPolicy() {
        return true;
    }

    /** Visibility of middleware-produced thinking previews and completed public messages. */
    /**
     * Whether a Step's reasoning is streamed live and whether it survives into the committed
     * message.
     *
     * @param preview stream reasoning deltas while the Step runs; they are visible only on the
     *     live connection
     * @param save keep the reasoning in the committed message so history and reconnects can replay
     *     it. With {@code save=false} reasoning is live-only: once the message is committed the
     *     live preview is cleared, so a reconnect or history read will not show it
     */
    public record ThinkingPolicy(boolean preview, boolean save) {
        static final ThinkingPolicy DISABLED = new ThinkingPolicy(false, false);
    }

    private final ThinkingPolicy thinking;
    private final Function<InvocationBinding, NativeAgent> factory;
    private final Map<String, String> executors;
    private final Map<String, ToolBinding> bindings;
    private final Map<String, NativeToolRecovery.Replay> replay;
    private final NativeToolRecovery.ModelCheck modelCheck;
    private final ModelExecutions modelExecutions;
    private final String modelRoute;
    private final Duration replyTimeout;
    private final Map<String, DurableTool> durableTools;
    private final AgentScopeToolHooks toolHooks;
    private final InterruptedRunHandler interruptedRunHandler;
    private final Set<String> resultMetadataKeys;

    private AgentScopeAdapter(
            Function<InvocationBinding, NativeAgent> factory,
            Map<String, String> executors,
            Map<String, ToolBinding> bindings) {
        this(
                factory,
                executors,
                bindings,
                null,
                null,
                ExecutionConfig.MODEL_DEFAULTS.getTimeout(),
                AgentScopeToolHooks.NONE,
                ThinkingPolicy.DISABLED,
                Map.of(),
                null,
                Map.of(),
                InterruptedRunHandler.RESUME,
                Set.of());
    }

    private AgentScopeAdapter(
            Function<InvocationBinding, NativeAgent> factory,
            Map<String, String> executors,
            Map<String, ToolBinding> bindings,
            ModelExecutions modelExecutions,
            String modelRoute,
            Duration replyTimeout,
            AgentScopeToolHooks toolHooks,
            ThinkingPolicy thinking,
            Map<String, NativeToolRecovery.Replay> replay,
            NativeToolRecovery.ModelCheck modelCheck,
            Map<String, DurableTool> durableTools,
            InterruptedRunHandler interruptedRunHandler,
            Set<String> resultMetadataKeys) {
        this.durableTools = Map.copyOf(durableTools);
        this.replay = Map.copyOf(replay);
        this.modelCheck = modelCheck;
        this.thinking = Objects.requireNonNull(thinking);
        this.interruptedRunHandler = Objects.requireNonNull(interruptedRunHandler);
        this.resultMetadataKeys = Set.copyOf(resultMetadataKeys);
        this.replyTimeout = replyTimeout;
        this.modelExecutions = modelExecutions;
        this.modelRoute = modelRoute;
        this.factory = factory;
        this.executors = Map.copyOf(executors);
        this.bindings = Map.copyOf(bindings);
        this.toolHooks = Objects.requireNonNull(toolHooks);
    }

    /** Register tools that re-enter their own code after a durable wait. */
    public AgentScopeAdapter withDurableTools(DurableTool... definitions) {
        var tools = new LinkedHashMap<>(durableTools);
        for (var definition : definitions) {
            var name = definition.schema().getName();
            if (executors.containsKey(name)
                    || replay.containsKey(name)
                    || tools.putIfAbsent(name, definition) != null)
                throw new IllegalArgumentException("Conflicting durable tool: " + name);
        }
        return new AgentScopeAdapter(
                factory,
                executors,
                bindings,
                modelExecutions,
                modelRoute,
                replyTimeout,
                toolHooks,
                thinking,
                replay,
                modelCheck,
                tools,
                interruptedRunHandler,
                resultMetadataKeys);
    }

    /** Configure durable tool hooks for this adapter's pinned Harness definition. */
    public AgentScopeAdapter withToolHooks(AgentScopeToolHooks hooks) {
        return new AgentScopeAdapter(
                factory,
                executors,
                bindings,
                modelExecutions,
                modelRoute,
                replyTimeout,
                hooks,
                thinking,
                replay,
                modelCheck,
                durableTools,
                interruptedRunHandler,
                resultMetadataKeys);
    }

    public AgentScopeAdapter withThinking(ThinkingPolicy policy) {
        return new AgentScopeAdapter(
                factory,
                executors,
                bindings,
                modelExecutions,
                modelRoute,
                replyTimeout,
                toolHooks,
                policy,
                replay,
                modelCheck,
                durableTools,
                interruptedRunHandler,
                resultMetadataKeys);
    }

    /** Configure native dispatches by tool name. Unlisted tools default to NEVER. */
    public AgentScopeAdapter withNativeToolRecovery(
            Map<String, NativeToolRecovery.Replay> policies, NativeToolRecovery.ModelCheck check) {
        if (policies.keySet().stream()
                .anyMatch(name -> executors.containsKey(name) || durableTools.containsKey(name)))
            throw new IllegalArgumentException("Replay policies apply only to native tools");
        return new AgentScopeAdapter(
                factory,
                executors,
                bindings,
                modelExecutions,
                modelRoute,
                replyTimeout,
                toolHooks,
                thinking,
                policies,
                check,
                durableTools,
                interruptedRunHandler,
                resultMetadataKeys);
    }

    /**
     * Publishes the listed {@code AgentResultEvent} metadata keys as one {@code x.result_metadata}
     * public event per Run. Msg-only native journals do not persist event metadata; replaying the
     * committed event keeps these values available after reconnect/restart.
     */
    public AgentScopeAdapter withResultMetadataKeys(String... keys) {
        var selected = new LinkedHashSet<String>();
        for (String key : keys) if (key != null && !key.isBlank()) selected.add(key);
        return new AgentScopeAdapter(
                factory,
                executors,
                bindings,
                modelExecutions,
                modelRoute,
                replyTimeout,
                toolHooks,
                thinking,
                replay,
                modelCheck,
                durableTools,
                interruptedRunHandler,
                selected);
    }

    /** Hand off reasoning to a lease-based Model Worker. */
    public AgentScopeAdapter withModelExecutions(ModelExecutions executions, String route) {
        return withModelExecutions(executions, route, ExecutionConfig.MODEL_DEFAULTS.getTimeout());
    }

    public AgentScopeAdapter withModelExecutions(
            ModelExecutions executions, String route, Duration replyTimeout) {
        if (replyTimeout.toMillis() < 1)
            throw new IllegalArgumentException("Model reply timeout must be positive");
        return new AgentScopeAdapter(
                factory,
                executors,
                bindings,
                Objects.requireNonNull(executions),
                DurableJson.text(route, "model route"),
                replyTimeout,
                toolHooks,
                thinking,
                replay,
                modelCheck,
                durableTools,
                interruptedRunHandler,
                resultMetadataKeys);
    }

    /**
     * Delegate to an isolated AgentScope child. Accept text, a single task field or a complete
     * Durable Input. Validate before creating a Thread so malformed calls have no child effects.
     */
    public static DelegationExecutor isolatedChild(
            SessionBackend backend, ThreadBinding child, int maxDepth) {
        if (!AgentScopeCheckpointCodec.STATE_VERSION.equals(child.stateVersion()))
            throw new IllegalArgumentException("Expected an AgentScope child state version");
        return DelegationExecutor.isolated(
                backend,
                child,
                maxDepth,
                request -> {
                    var input = request.call().arguments();
                    if (input.isObject() && input.size() == 1 && input.path("task").isTextual())
                        input = input.get("task");
                    if (input.isTextual() && !input.textValue().isBlank())
                        input = DurableJson.value(DurableMessages.Input.text(input.textValue()));
                    DurableProtocol.validate("input", input);
                    return input;
                });
    }

    /** Registers schemas from the same immutable definitions used by the remote worker. */
    public static AgentScopeAdapter forReAct(
            Function<Binding, ReActAgent.Builder> factory, Collection<ToolBinding> tools) {
        var frozen = ToolBinding.catalog(tools);
        return createReAct(factory, ToolBinding.routes(frozen.values()), frozen);
    }

    /** A host-provided deployment connection. Resolving a target constructs only a local adapter. */
    public record Deployment(Function<String, HarnessAdapter> agents) {
        public Deployment {
            Objects.requireNonNull(agents, "agents");
        }

        public AsyncSubagent.Target agent(String definition) {
            return new Deployed(this, DurableJson.text(definition, "remote definition"));
        }
    }

    private record Deployed(Deployment deployment, String definition)
            implements AsyncSubagent.Target {}

    /** Assemble the root and its allowed workers without invoking any Harness builder factory. */
    public static HarnessModule forHarness(HarnessAgent.Definition root) {
        return (backend, allowWakeups) -> {
            var children = new ArrayList<Registration>();
            var allowed = new ArrayList<DurableSubagentTools.Child>();
            for (var child : root.subagents()) {
                HarnessAdapter adapter;
                if (child.target() instanceof AsyncSubagent.Local local) {
                    adapter = forHarness(ignored -> local.factory().get(), List.of());
                } else if (child.target() instanceof Deployed deployed) {
                    adapter = deployed.deployment().agents().apply(deployed.definition());
                } else {
                    throw new IllegalArgumentException("Unsupported async target: " + child.name());
                }
                // Root-scoped keys allow different routers to use the same model-facing role name.
                String key = "async-child-" + DurableJson.hash(List.of(root.name(), child.name()));
                children.add(new Registration(key, root.version(), adapter));
                allowed.add(
                        new DurableSubagentTools.Child(
                                child.name(),
                                child.description(),
                                new ThreadBinding(
                                        key, root.version(), adapter.capabilities().stateVersion()),
                                true,
                                child.includeParentContext(),
                                child.wakeOnCompletion()));
            }
            Function<Binding, HarnessAgent.Builder> factory = ignored -> root.factory().get();
            if (allowed.isEmpty()) {
                return new HarnessBundle(
                        new Registration(
                                root.name(), root.version(), forHarness(factory, List.of())),
                        children,
                        Map.of());
            }
            String route = "async-jobs-" + DurableJson.hash(List.of(root.name(), root.version()));
            var jobs = new DurableSubagentTools(backend, route, allowWakeups, allowed);
            return new HarnessBundle(
                    new Registration(
                            root.name(), root.version(), forHarness(factory, jobs.bindings())),
                    children,
                    Map.of(route, jobs.executor()));
        };
    }

    public static AgentScopeAdapter forHarness(
            Function<Binding, HarnessAgent.Builder> factory, Collection<ToolBinding> tools) {
        return forHarness(factory, tools, InterruptedRunHandler.RESUME);
    }

    public static AgentScopeAdapter forHarness(
            Function<Binding, HarnessAgent.Builder> factory,
            Collection<ToolBinding> tools,
            InterruptedRunHandler interruptedRunHandler) {
        var frozen = ToolBinding.catalog(tools);
        return createHarness(
                factory, ToolBinding.routes(frozen.values()), frozen, interruptedRunHandler);
    }

    public static AgentScopeAdapter forReAct(
            Function<Binding, ReActAgent.Builder> factory, Map<String, String> executors) {
        return createReAct(factory, executors, Map.of());
    }

    /**
     * Configures the policy for native runs left unfinished by a previous host. The default
     * ({@link InterruptedRunHandler#RESUME}) keeps automatic resume; a handler may settle the
     * Turn as INTERRUPTED instead of replaying the abandoned invocation.
     */
    public static AgentScopeAdapter forReAct(
            Function<Binding, ReActAgent.Builder> factory,
            Map<String, String> executors,
            InterruptedRunHandler interruptedRunHandler) {
        return createReAct(factory, executors, Map.of(), interruptedRunHandler, Set.of());
    }

    private static AgentScopeAdapter createReAct(
            Function<Binding, ReActAgent.Builder> factory,
            Map<String, String> executors,
            Map<String, ToolBinding> bindings) {
        return createReAct(factory, executors, bindings, InterruptedRunHandler.RESUME, Set.of());
    }

    private static AgentScopeAdapter createReAct(
            Function<Binding, ReActAgent.Builder> factory,
            Map<String, String> executors,
            Map<String, ToolBinding> bindings,
            InterruptedRunHandler interruptedRunHandler,
            Set<String> resultMetadataKeys) {
        Objects.requireNonNull(factory);
        return new AgentScopeAdapter(
                invocation -> {
                    var builder =
                            Objects.requireNonNull(
                                    factory.apply(invocation.binding()),
                                    "ReAct factory returned null builder");
                    var agent =
                            builder.journalEnabled(true)
                                    .threadJournalStore(invocation.journalStore())
                                    .build();
                    try {
                        AgentScopeToolExecutor.registerSchemas(
                                agent.getToolkit(), bindings.values());
                        route(agent.getToolkit(), executors.keySet());
                    } catch (RuntimeException error) {
                        agent.close();
                        throw error;
                    }
                    return new NativeAgent() {
                        public Toolkit toolkit() {
                            return agent.getToolkit();
                        }

                        public ThreadJournal log(RuntimeContext context) {
                            return agent.threadJournal(context);
                        }

                        public ToolResultBlock replay(ToolUseBlock call, RuntimeContext context) {
                            return replayNative(agent.getToolkit(), agent, call, context);
                        }

                        public Flux<AgentEvent> stream(List<Msg> input, RuntimeContext context) {
                            return agent.streamEvents(input, context);
                        }

                        public void close() {
                            agent.close();
                        }
                    };
                },
                executors,
                bindings,
                null,
                null,
                ExecutionConfig.MODEL_DEFAULTS.getTimeout(),
                AgentScopeToolHooks.NONE,
                ThinkingPolicy.DISABLED,
                Map.of(),
                null,
                Map.of(),
                interruptedRunHandler,
                resultMetadataKeys);
    }

    public static AgentScopeAdapter forHarness(
            Function<Binding, HarnessAgent.Builder> factory, Map<String, String> executors) {
        return forHarness(factory, executors, InterruptedRunHandler.RESUME);
    }

    public static AgentScopeAdapter forHarness(
            Function<Binding, HarnessAgent.Builder> factory,
            Map<String, String> executors,
            InterruptedRunHandler interruptedRunHandler) {
        return createHarness(factory, executors, Map.of(), interruptedRunHandler);
    }

    private static AgentScopeAdapter createHarness(
            Function<Binding, HarnessAgent.Builder> factory,
            Map<String, String> executors,
            Map<String, ToolBinding> bindings,
            InterruptedRunHandler interruptedRunHandler) {
        Objects.requireNonNull(factory);
        return new AgentScopeAdapter(
                invocation -> {
                    var binding = invocation.binding();
                    // Harness memory work, when the application enables it, must finish inside
                    // the recoverable native phase.
                    binding.context().put(MemoryFlushMiddleware.INLINE_CONTEXT_KEY, true);
                    var builder =
                            Objects.requireNonNull(
                                    factory.apply(binding),
                                    "Harness factory returned null builder");
                    var agent =
                            builder.journalEnabled(true)
                                    .threadJournalStore(invocation.journalStore())
                                    .executionHostHandlesAsyncWork()
                                    .build();
                    try {
                        AgentScopeToolExecutor.registerSchemas(
                                agent.getToolkit(), bindings.values());
                        route(agent.getToolkit(), executors.keySet());
                    } catch (RuntimeException error) {
                        agent.close();
                        throw error;
                    }
                    return new NativeAgent() {
                        public Toolkit toolkit() {
                            return agent.getToolkit();
                        }

                        public ThreadJournal log(RuntimeContext context) {
                            return agent.threadJournal(context);
                        }

                        public ToolResultBlock replay(ToolUseBlock call, RuntimeContext context) {
                            return replayNative(agent.getToolkit(), agent, call, context);
                        }

                        public Flux<AgentEvent> stream(List<Msg> input, RuntimeContext context) {
                            return agent.streamEvents(input, context);
                        }

                        public void close() {
                            agent.close();
                        }
                    };
                },
                executors,
                bindings,
                null,
                null,
                ExecutionConfig.MODEL_DEFAULTS.getTimeout(),
                AgentScopeToolHooks.NONE,
                ThinkingPolicy.DISABLED,
                Map.of(),
                null,
                Map.of(),
                interruptedRunHandler,
                Set.of());
    }

    private static void route(Toolkit toolkit, Set<String> names) {
        for (var name : names) {
            var tool = toolkit.getTool(name);
            if (tool == null)
                throw new DurableException(
                        DurableException.Code.INCOMPATIBLE,
                        "Missing schema for routed tool: " + name);
            toolkit.routeExternally(name);
        }
    }

    @Override
    public Capabilities capabilities() {
        return new Capabilities(
                AgentScopeCheckpointCodec.STATE_VERSION,
                RecoveryBoundary.TOOL_BOUNDARY,
                EventDelivery.DELTA,
                true,
                List.of("text", "image", "audio", "video"),
                new Features(true, true));
    }

    @Override
    public void execute(HarnessContext context) {
        if (pauseIfRequested(context)) return;
        if (context.draining()) return;
        var frame = context.initialFrame();
        var turnId = context.lease().turnId();
        BackendThreadJournal log;
        try (var timing = PreparationTiming.start("journal.restore", turnId)) {
            log =
                    new BackendThreadJournal(
                            context, executors, bindings, thinking, replay, durableTools);
        }
        if (declineInterruptedRun(context, log)) return;
        // Use the projection's uncertain set, not the in-memory unsettled map: an UNKNOWN outcome
        // can leave a call uncertain in the projection while the unsettled map is already clear.
        // Skipping reconciliation here lets InvocationRecorder reject the run on every claim.
        if (resolveNativeToolOutcomes(context, log, JournalProjection.read(log)) == null) return;
        var nativeCalls = new HashSet<String>();
        var dispatches = new ArrayList<NativeToolRecovery.Dispatch>();
        if (log.hasUnsettledNativeTools(turnId)) {
            var projection = JournalProjection.read(log);
            if (!frame.signals().stream()
                    .anyMatch(
                            signal ->
                                    WaitCondition.NATIVE_TOOL_RECONCILIATION.equals(
                                            signal.key()))) {
                nativeCalls.addAll(projection.uncertainToolCalls());
                frame.tools().forEach(tool -> nativeCalls.remove(tool.request().call().callId()));
                for (var event : log.scan(log.recoveryPosition(), log.head().seq())) {
                    if ("tool/dispatch".equals(event.type())
                            && turnId.equals(event.turnId())
                            && nativeCalls.contains(event.data().get("toolCallId"))) {
                        var dispatch = NativeToolRecovery.dispatch(frame.definition().key(), event);
                        if (dispatch.replay() == NativeToolRecovery.Replay.SAFE
                                || modelCheck != null) dispatches.add(dispatch);
                    }
                }
                if (!nativeCalls.isEmpty() && dispatches.isEmpty()) {
                    parkNativeToolOutcomes(context, log, nativeCalls, false);
                    return;
                }
            }
        }
        var hooks =
                new ToolHookJournal(toolHooks, frame.definition(), context.lease().turnId(), log);
        var host =
                new AgentScopeExecutionHost(
                        context, log, modelExecutions, modelRoute, replyTimeout, hooks);
        if (host.pending()) host.restoreEntry();
        else if (completeInvocation(context, log, false)) return;
        var input = new ArrayList<Msg>();
        var results = new ArrayList<ToolResultBlock>();
        var confirmations = new ArrayList<ConfirmResult>();
        var consumed = new ArrayList<String>();
        if (frame.turn().waiting() != null && "continue".equals(frame.turn().waiting().key()))
            frame.signals().stream()
                    .filter(signal -> "continue".equals(signal.key()))
                    .forEach(signal -> consumed.add(signal.id()));
        for (var request : ThreadInteractions.pending(log).values()) {
            if (!frame.turn().turnId().equals(request.turnId())) continue;
            String id = String.valueOf(request.data().get("requestId"));
            var call =
                    JsonUtils.getJsonCodec()
                            .convertValue(request.data().get("call"), ToolUseBlock.class);
            if (request.data().get("phaseBinding") instanceof String pinned) {
                var tool = durableTools.get(call.getName());
                if (tool == null || !tool.binding().equals(pinned))
                    throw new DurableException(
                            DurableException.Code.INCOMPATIBLE,
                            "Recoverable tool definition changed: " + call.getName());
            }
            if ("external_execution".equals(request.data().get("kind"))
                    && request.data().containsKey("phaseBinding")) {
                var tool = durableTools.get(call.getName());
                var previous = frame.toolPhases().get(call.getId());
                if (previous == null || previous.result() == null) {
                    ToolPhaseRunner.advance(context, preserveCheckpoint(log), tool, call, previous);
                    return;
                }
                var value = DurableJson.value(previous.result());
                results.add(
                        normalizeExternalResult(
                                log,
                                hooks,
                                turnId,
                                TransactionalSessionBackend.executionId(
                                        frame.definition().key(), turnId, call.getId()),
                                call,
                                manualToolResult(call, value),
                                DurableJson.hash(value)));
                continue;
            }
            var execution =
                    frame.tools().stream()
                            .filter(t -> t.request().call().callId().equals(call.getId()))
                            .findFirst();
            if ("external_execution".equals(request.data().get("kind")) && execution.isPresent()) {
                var result = execution.get().result();
                if (!result.state().terminal()) {
                    waitFor(context, log, null);
                    return;
                }
                var tool = execution.get();
                results.add(
                        normalizeExternalResult(
                                log,
                                hooks,
                                frame.turn().turnId(),
                                tool.request().executionId(),
                                call,
                                AgentScopeToolResults.convert(call, result),
                                DurableJson.hash(result)));
                continue;
            }
            String signalKey = "interaction:" + id;
            var signal =
                    frame.signals().stream().filter(s -> s.key().equals(signalKey)).findFirst();
            if (signal.isEmpty()) {
                waitFor(context, log, new WaitCondition(signalKey, 0));
                return;
            }
            if ("confirmation".equals(request.data().get("kind"))) {
                if (!signal.get().value().isBoolean())
                    throw new DurableException(
                            DurableException.Code.INVALID, "Confirmation signal must be boolean");
                confirmations.add(new ConfirmResult(signal.get().value().asBoolean(), call));
            } else if ("external_execution".equals(request.data().get("kind"))) {
                var value = signal.get().value();
                results.add(
                        normalizeExternalResult(
                                log,
                                hooks,
                                frame.turn().turnId(),
                                TransactionalSessionBackend.executionId(
                                        frame.definition().key(),
                                        frame.turn().turnId(),
                                        call.getId()),
                                call,
                                manualToolResult(call, value),
                                DurableJson.hash(value)));
            } else
                throw new DurableException(
                        DurableException.Code.INCOMPATIBLE, "Unknown native interaction kind");
            consumed.add(signal.get().id());
        }
        if (!results.isEmpty())
            input.add(
                    ToolResultMessage.builder()
                            .id(
                                    "results:"
                                            + DurableJson.hash(
                                                    results.stream()
                                                            .map(ToolResultBlock::getId)
                                                            .toList()))
                            .results(results)
                            .build());
        if (!confirmations.isEmpty())
            input.add(
                    UserMessage.builder()
                            .id("confirmation:" + DurableJson.hash(consumed))
                            .textContent("")
                            .metadata(Map.of(Msg.METADATA_CONFIRM_RESULTS, confirmations))
                            .build());
        var inputMessageId = frame.turn().inputMessageId();
        if (inputMessageId != null && !hasAppliedInput(log, frame.turn().turnId(), inputMessageId))
            input.add(AgentScopeMessages.input(frame.input(), inputMessageId));
        log.consuming(consumed);
        String runId;
        try (var timing = PreparationTiming.start("run.prepare", turnId)) {
            runId =
                    frame.invocationWorkspaceVersion() == null
                            ? context.prepareRun().runId()
                            : context.plannedRunId();
        }
        var runtimeContext =
                RuntimeContext.builder()
                        .userId(frame.definition().key().session().namespace())
                        .sessionId(frame.definition().key().session().sessionId())
                        .threadId(frame.definition().key().threadId())
                        .runId(runId)
                        .turnId(frame.turn().turnId())
                        .put(HarnessContext.class, context)
                        .put(AgentExecutionHost.class, host)
                        .put(ModelInvocation.class, host)
                        .build();
        if (context.settings().hasModelLimits())
            runtimeContext.put(ModelCallPolicy.CONTEXT_KEY, new ModelBudget(context));
        // A local cancellation must stop model effects before the runtime fences the attempt.
        context.registerLocalAbort(
                () -> io.agentscope.core.journal.RecordedModels.cancelTurn(frame.turn().turnId()));
        ThreadJournalStore logs =
                (key, ignored) -> {
                    if (!Objects.equals(
                                    key.userId(), frame.definition().key().session().namespace())
                            || !key.sessionId()
                                    .equals(frame.definition().key().session().sessionId())
                            || !key.threadId().equals(frame.definition().key().threadId()))
                        throw new DurableException(
                                DurableException.Code.INVALID,
                                "Agent tried to open a different Thread");
                    return log;
                };
        var workspace =
                new DurableWorkspaceStore(
                        context,
                        host::resourceIdentity,
                        host::resourceTimestamp,
                        host::beforeWorkspaceMutation,
                        log);
        host.workspace(workspace);
        var construction = PreparationTiming.start("agent.construct", turnId);
        try (var agent =
                factory.apply(
                        new InvocationBinding(
                                new Binding(frame.definition(), runtimeContext, workspace),
                                logs))) {
            if (construction != null) construction.close();
            if (agent.log(runtimeContext) != log)
                throw new DurableException(
                        DurableException.Code.INCOMPATIBLE,
                        "Adapter did not install the invocation journal");
            for (var tool : durableTools.values()) {
                if (agent.toolkit().getTool(tool.schema().getName()) != null)
                    throw new DurableException(
                            DurableException.Code.INCOMPATIBLE,
                            "Duplicate Toolkit registration: " + tool.schema().getName());
                agent.toolkit().registerSchema(tool.schema());
            }
            host.toolkit(agent.toolkit());
            if (!nativeCalls.isEmpty()) {
                for (var dispatch : dispatches) {
                    if (!nativeCalls.contains(dispatch.call().getId())) continue;
                    if (pauseIfRequested(context)
                            || context.draining()
                            || context.frame().turn().cancellationRequested()) return;
                    runtimeContext.setAgentState(JournalProjection.read(log).restore());
                    ToolResultBlock result;
                    String reason;
                    if (dispatch.replay() == NativeToolRecovery.Replay.SAFE) {
                        result = agent.replay(dispatch.call(), runtimeContext);
                        reason = "safe replay " + dispatch.actionId();
                    } else {
                        var verified = modelCheck.check(dispatch);
                        if (verified.isEmpty()) continue;
                        result = verified.get().result();
                        reason =
                                "verified "
                                        + dispatch.actionId()
                                        + " "
                                        + verified.get().evidenceRef();
                    }
                    if (!NativeToolRecovery.terminal(result)) continue;
                    if (!dispatch.call().getId().equals(result.getId())
                            || !dispatch.call().getName().equals(result.getName()))
                        throw new DurableException(
                                DurableException.Code.CONFLICT,
                                "Native recovery result identity differs");
                    var call = dispatch.call();
                    var normalized =
                            normalizeExternalResult(
                                    log,
                                    hooks,
                                    frame.turn().turnId(),
                                    TransactionalSessionBackend.executionId(
                                            frame.definition().key(),
                                            frame.turn().turnId(),
                                            call.getId()),
                                    call,
                                    result,
                                    DurableJson.hash(result));
                    ThreadRecovery.reconcileOne(log, normalized, reason);
                    nativeCalls.remove(dispatch.call().getId());
                }
                if (!nativeCalls.isEmpty())
                    parkNativeToolOutcomes(context, log, nativeCalls, false);
                return;
            }
            // A view fixed by the claim can recover without a separate native start commit.
            host.deferInvocationStart(workspace.pinInvocationWorkspace());
            // Framework-level cancellation backstop: poll the durable cancel flag so the
            // model stream is disposed within 200ms even if the host's abort hook misses an
            // in-flight subscription. The hook above remains the primary (synchronous) path.
            agent.stream(List.copyOf(input), runtimeContext)
                    .doOnNext(event -> publishResultMetadata(context, log, runtimeContext, event))
                    .takeUntilOther(
                            Flux.interval(Duration.ofMillis(200))
                                    .filter(
                                            ignored -> {
                                                if (!context.cancelled()) return false;
                                                io.agentscope.core.journal.RecordedModels
                                                        .cancelTurn(turnId);
                                                return true;
                                            })
                                    .next()
                                    .then())
                    .blockLast();
            // Result metadata may arrive after the recorder's final commit; publish its replayable
            // public event now. Best effort: an optional payload never fails the Run.
            log.flushQueuedResultMetadata(turnId);
        } catch (DurableException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            // Reactor and the native journal may wrap a Durable storage or fencing failure.
            var seen = new HashSet<Throwable>();
            for (Throwable cause = failure.getCause();
                    cause != null && seen.add(cause);
                    cause = cause.getCause()) {
                if (cause instanceof DurableException durableFailure) throw durableFailure;
            }
            // Use Core's provider-aware classification (429/5xx, transport/timeouts). The
            // framework Runtime stays independent of Core and still owns the retry budget.
            throw new DurableException(
                    ExecutionConfig.RETRYABLE_ERRORS.test(failure)
                            ? DurableException.Code.UNAVAILABLE
                            : DurableException.Code.INVALID,
                    failure.getMessage() == null
                            ? "Native invocation failed"
                            : failure.getMessage(),
                    failure);
        }
        if (pauseIfRequested(context)) return;
        if (host.yieldingForDrain()) return;
        if (host.waitingForNativeReconciliation()) {
            parkNativeToolOutcomes(
                    context, log, JournalProjection.read(log).uncertainToolCalls(), false);
            return;
        }
        if (host.waitingForModel() != null) {
            waitFor(context, log, host.waitingForModel());
            return;
        }
        if (host.pending())
            throw new DurableException(
                    DurableException.Code.UNAVAILABLE, "Native finalization is incomplete");
        if (completeInvocation(context, log, true)) return;
        var pending =
                ThreadInteractions.pending(log).values().stream()
                        .filter(e -> context.lease().turnId().equals(e.turnId()))
                        .findFirst();
        if (pending.isPresent()) {
            var request = pending.get();
            var call =
                    JsonUtils.getJsonCodec()
                            .convertValue(request.data().get("call"), ToolUseBlock.class);
            if ("external_execution".equals(request.data().get("kind"))
                    && request.data().containsKey("phaseBinding")) return;
            boolean automatic =
                    "external_execution".equals(request.data().get("kind"))
                            && executors.containsKey(call.getName());
            waitFor(
                    context,
                    log,
                    automatic
                            ? null
                            : new WaitCondition(
                                    "interaction:" + request.data().get("requestId"), 0));
        } else {
            waitFor(context, log, new WaitCondition("continue", 0));
        }
    }

    /**
     * Queues selected result-event metadata for the next native commit and publishes a live copy.
     * The committed x.result_metadata event is the replay source; the live copy is best effort.
     */
    private void publishResultMetadata(
            HarnessContext harnessContext,
            BackendThreadJournal log,
            RuntimeContext context,
            AgentEvent event) {
        if (resultMetadataKeys.isEmpty()) return;
        var attached = event.getMetadata();
        if (attached == null || attached.isEmpty()) return;
        var selected = new LinkedHashMap<String, Object>();
        for (String key : resultMetadataKeys)
            if (attached.containsKey(key)) selected.put(key, attached.get(key));
        if (selected.isEmpty()) return;
        // An unserializable optional payload must not fail an invocation that already produced a
        // result.
        try {
            DurableJson.value(selected);
        } catch (RuntimeException ignored) {
            return;
        }
        log.queueResultMetadata(context.getRunId(), selected);
        try {
            harnessContext.publish(
                    List.of(
                            new LiveEventInput(
                                    "x.result_metadata:"
                                            + context.getRunId()
                                            + ":"
                                            + DurableJson.hash(selected),
                                    System.currentTimeMillis(),
                                    "x.result_metadata",
                                    DurableJson.value(selected),
                                    context.getRunId(),
                                    null)));
        } catch (RuntimeException ignored) {
            // The committed event still carries the metadata for reconnect replay.
        }
    }

    private static ToolResultBlock manualToolResult(ToolUseBlock call, JsonNode value) {
        if (ToolResponse.matches(value)) {
            var response = DurableJson.convert(value, ToolResponse.class);
            return new ToolResultBlock(
                            call.getId(),
                            call.getName(),
                            AgentScopeMessages.nativeContent(response.content()))
                    .withState(response.error() ? ToolResultState.ERROR : ToolResultState.SUCCESS);
        }
        return ToolResultBlock.text(value.isTextual() ? value.asText() : value.toString())
                .withIdAndName(call.getId(), call.getName())
                .withState(ToolResultState.SUCCESS);
    }

    private static ToolResultBlock normalizeExternalResult(
            BackendThreadJournal log,
            ToolHookJournal hooks,
            String turnId,
            String executionId,
            ToolUseBlock call,
            ToolResultBlock source,
            String digest) {
        return hooks.normalize(
                        executionId,
                        call,
                        source,
                        digest,
                        fact ->
                                log.append(
                                        turnId,
                                        List.of(
                                                Map.entry(
                                                        DurableEventSchemas.TOOL_NORMALIZED,
                                                        fact))))
                .block();
    }

    private record NativeInvocation(String runId, RunOutcome outcome, Msg output) {}

    /** Reads invocation facts only; native journals do not own the durable Turn state. */
    private static NativeInvocation latestInvocation(ThreadJournal log, String turnId) {
        String runId = null;
        RunOutcome outcome = null;
        Msg output = null;
        for (var event : log.scanMetadata(log.recoveryPosition(), log.head().seq())) {
            if ("state/restored".equals(event.type())) {
                runId = null;
                outcome = null;
                output = null;
            }
            if (!turnId.equals(event.turnId())) continue;
            if ("run/start".equals(event.type())) {
                runId = event.executionRunId();
                outcome = null;
                output = null;
            }
            if (!Objects.equals(runId, event.executionRunId())) continue;
            if ("run/output".equals(event.type()))
                output =
                        JsonUtils.getJsonCodec()
                                .convertValue(
                                        log.materialize(event).data().get("message"), Msg.class);
            if ("run/end".equals(event.type()))
                outcome = JsonUtils.getJsonCodec().convertValue(event.data(), RunOutcome.class);
        }
        return outcome == null ? null : new NativeInvocation(runId, outcome, output);
    }

    private static boolean hasAppliedInput(ThreadJournal log, String turnId, String inputId) {
        boolean applied = false;
        for (var event : log.scanMetadata(log.recoveryPosition(), log.head().seq())) {
            if ("state/restored".equals(event.type())) applied = false;
            if ("input/applied".equals(event.type())
                    && turnId.equals(event.turnId())
                    && inputId.equals(event.data().get("inputId"))) applied = true;
        }
        return applied;
    }

    private static JournalAppend preserveCheckpoint(BackendThreadJournal log) {
        return new JournalAppend(log.head().seq(), List.of(), true, List.of(), 0);
    }

    private static boolean completeInvocation(
            HarnessContext context, BackendThreadJournal log, boolean continueIfPending) {
        var turnId = context.lease().turnId();
        var invocation = latestInvocation(log, turnId);
        if (invocation == null) return false;
        var outcome = invocation.outcome();
        if (outcome.status() != RunOutcome.Status.COMPLETED
                && outcome.status() != RunOutcome.Status.FAILED) return false;
        // A failed invocation can be retried by its host. Only explicit semantic results end a
        // task.
        if (outcome.status() == RunOutcome.Status.FAILED
                && !GenerateReason.MAX_ITERATIONS.name().equals(outcome.reason())
                && !GenerateReason.ALL_TOOLS_DENIED.name().equals(outcome.reason())) return false;
        boolean succeeded = outcome.status() == RunOutcome.Status.COMPLETED;
        var status = succeeded ? TurnStatus.SUCCEEDED : TurnStatus.FAILED;
        long revision = context.commitRevision();
        try {
            context.commit(
                    new Commit(
                            "native-finished:" + invocation.runId(),
                            revision,
                            null,
                            List.of(),
                            List.of(),
                            List.of(),
                            List.of(),
                            status,
                            null,
                            DurableJson.value(
                                    invocation.output() == null
                                            ? null
                                            : AgentScopeMessages.output(
                                                    invocation.output(),
                                                    log.messageId(turnId, invocation.output()),
                                                    log.savesThinking())),
                            status == TurnStatus.FAILED ? outcome.reason() : null,
                            preserveCheckpoint(log)));
        } catch (DurableException conflict) {
            if (conflict.code() != DurableException.Code.CONFLICT) throw conflict;
            var latest = context.pendingInputs();
            if (succeeded && !latest.signals().isEmpty())
                return continueInvocation(
                        context,
                        log,
                        continueIfPending,
                        invocation.runId(),
                        latest.control().revision());
            if (latest.control().revision() == revision) throw conflict;
            throw new DurableException(
                    DurableException.Code.UNAVAILABLE,
                    "Turn changed while settling the invocation; retry from current state",
                    conflict);
        }
        return true;
    }

    private static boolean continueInvocation(
            HarnessContext context,
            BackendThreadJournal log,
            boolean continueIfPending,
            String runId,
            long revision) {
        if (!continueIfPending) return false;
        context.commit(
                new Commit(
                        "continue:" + runId,
                        revision,
                        null,
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        TurnStatus.RUNNING,
                        null,
                        null,
                        null,
                        preserveCheckpoint(log)));
        return true;
    }

    private static boolean pauseIfRequested(HarnessContext context) {
        if (context.control().status() != TurnStatus.PAUSING) return false;
        var frame = context.frame();
        if (frame.turn().status() != TurnStatus.PAUSING) return false;
        context.commit(
                new Commit(
                        "paused:" + UUID.randomUUID(),
                        frame.turn().revision(),
                        frame.checkpoint(),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        TurnStatus.PAUSED,
                        frame.turn().waiting(),
                        null,
                        null));
        return true;
    }

    private static void waitFor(
            HarnessContext context, BackendThreadJournal log, WaitCondition condition) {
        var control = context.verifyControl();
        context.commit(
                new Commit(
                        "yield:" + UUID.randomUUID(),
                        control.revision(),
                        null,
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        TurnStatus.WAITING,
                        condition,
                        null,
                        null,
                        preserveCheckpoint(log)));
    }

    private JournalProjection resolveNativeToolOutcomes(
            HarnessContext context, BackendThreadJournal log, JournalProjection projection) {
        return resolveNativeToolOutcomes(context, log, projection, TurnStatus.SUCCEEDED, true);
    }

    private JournalProjection resolveNativeToolOutcomes(
            HarnessContext context,
            BackendThreadJournal log,
            JournalProjection projection,
            TurnStatus settlementStatus) {
        return resolveNativeToolOutcomes(context, log, projection, settlementStatus, true);
    }

    private JournalProjection resolveNativeToolOutcomes(
            HarnessContext context,
            BackendThreadJournal log,
            JournalProjection projection,
            TurnStatus settlementStatus,
            boolean parkIfUnresolved) {
        var pending = projection.uncertainToolCalls();
        if (pending.isEmpty()) return projection;
        if (escalateUnknownOutcomes(
                context, log, context.lease().turnId(), projection, settlementStatus)) return null;
        var frame = context.frame();
        var evidence =
                frame.signals().stream()
                        .filter(
                                signal ->
                                        WaitCondition.NATIVE_TOOL_RECONCILIATION.equals(
                                                signal.key()))
                        .findFirst();
        if (evidence.isEmpty()) {
            // A normal execution parks and waits for host evidence. Settlement must not: the Turn
            // is closing, so unresolved calls are synthesized (INTERRUPTED) further down instead
            // of parking a CANCELLING Turn forever.
            if (!parkIfUnresolved) return projection;
            parkNativeToolOutcomes(context, log, pending, false);
            return null;
        }
        var signal = evidence.get();
        var reconciliation = matchNativeEvidence(signal, pending);
        if (reconciliation == null) {
            context.rejectNativeToolReconciliation(signal);
            parkNativeToolOutcomes(context, log, pending, true);
            return null;
        }
        var calls = new LinkedHashMap<String, ToolUseBlock>();
        for (var message : projection.restore().getContext())
            for (var call : message.getContentBlocks(ToolUseBlock.class))
                if (pending.contains(call.getId())) calls.put(call.getId(), call);
        if (!calls.keySet().equals(pending)
                || !context.lease().turnId().equals(projection.positionTurnId()))
            throw new DurableException(
                    DurableException.Code.CONFLICT,
                    "Native tool request does not match the current checkpoint");
        String turnId = frame.turn().turnId();
        var hooks = new ToolHookJournal(toolHooks, frame.definition(), turnId, log);
        var outcomes = new LinkedHashMap<String, ToolResultBlock>();
        for (var result : reconciliation.outcomes()) {
            var call = calls.get(result.getId());
            String executionId =
                    TransactionalSessionBackend.executionId(
                            frame.definition().key(), turnId, call.getId());
            outcomes.put(
                    call.getId(),
                    normalizeExternalResult(
                            log,
                            hooks,
                            turnId,
                            executionId,
                            call,
                            result.withIdAndName(call.getId(), call.getName()),
                            DurableJson.hash(result)));
        }
        log.consuming(List.of(signal.id()));
        ThreadRecovery.reconcile(log, outcomes, reconciliation.evidenceRef());
        return JournalProjection.read(log);
    }

    private static NativeToolReconciliation matchNativeEvidence(
            Signal signal, Set<String> pending) {
        try {
            var command = DurableJson.convert(signal.value(), NativeToolReconciliation.class);
            if (command != null
                    && command.signalId().equals(signal.id())
                    && command.outcomes().stream()
                            .map(ToolResultBlock::getId)
                            .collect(Collectors.toSet())
                            .equals(pending)) return command;
        } catch (DurableException malformed) {
            if (malformed.code() != DurableException.Code.INVALID) throw malformed;
        }
        return null;
    }

    /** Bounded UNKNOWN settlement: at most this many wakeups while native outcomes stay missing. */
    private static final int UNKNOWN_SETTLE_ATTEMPTS = 3;

    /** Absolute cap on waiting for native outcomes before settling them as UNKNOWN. */
    private static final long UNKNOWN_SETTLE_WINDOW_MILLIS = 60L * 1000;

    /** One waiting stretch between wakeups; the runtime re-invokes the host past the deadline. */
    private static final long UNKNOWN_PARK_MILLIS = 20_000;

    /** Model-facing warning carried by every UNKNOWN-settled tool result. */
    static final String UNKNOWN_OUTCOME_WARNING =
            "Outcome unknown: this tool call was still running when the Turn was interrupted."
                    + " Do not assume it succeeded, failed, or had any side effect."
                    + " Verify the external state before retrying anything that is not idempotent.";

    private record ReconcilingWait(
            long startedAt, int attempt, List<String> pending, long deadline) {}

    /** Latest reconciliation wait episode for this Turn, or null before the first park. */
    private static ReconcilingWait reconcilingWait(BackendThreadJournal log, String turnId) {
        ReconcilingWait last = null;
        for (var event : log.scanMetadata(log.recoveryPosition(), log.head().seq())) {
            if (!turnId.equals(event.turnId())
                    || !DurableEventSchemas.WAIT_RECONCILING.equals(event.type())) continue;
            var data = log.materialize(event).data();
            long startedAt =
                    data.get("startedAt") instanceof Number started ? started.longValue() : 0L;
            int attempt = data.get("attempt") instanceof Number count ? count.intValue() : 0;
            var pending = new ArrayList<String>();
            if (data.get("pending") instanceof List<?> ids)
                for (var id : ids) pending.add(String.valueOf(id));
            long deadline = data.get("deadline") instanceof Number until ? until.longValue() : 0L;
            last = new ReconcilingWait(startedAt, attempt, List.copyOf(pending), deadline);
        }
        return last;
    }

    /**
     * Settles native tools as UNKNOWN once the wait bound is exhausted: 30 wakeups or 10 minutes
     * with the same calls still unconfirmed. Frame-level external executions keep their own
     * deadlines and still conflict here.
     */
    private boolean escalateUnknownOutcomes(
            HarnessContext context,
            BackendThreadJournal log,
            String turnId,
            JournalProjection projection,
            TurnStatus settlementStatus) {
        var uncertain = projection.uncertainToolCalls().stream().sorted().toList();
        if (uncertain.isEmpty()) return false;
        var wait = reconcilingWait(log, turnId);
        if (wait == null || !wait.pending().equals(uncertain)) return false;
        long now = context.frame().now();
        if (wait.attempt() < UNKNOWN_SETTLE_ATTEMPTS
                && now - wait.startedAt() < UNKNOWN_SETTLE_WINDOW_MILLIS) return false;
        // The pending set is exactly the native calls whose outcomes never arrived; frame-level
        // external executions keep their own deadlines and are not in this set.
        settleUnknown(context, uncertain, settlementStatus);
        return true;
    }

    /**
     * Offers an interrupted native run to the configured {@link InterruptedRunHandler}. The
     * default handler resumes, so the journal is only read when a policy is installed.
     *
     * @return {@code true} when the Turn was settled and must not execute
     */
    private boolean declineInterruptedRun(HarnessContext context, BackendThreadJournal log) {
        if (interruptedRunHandler == InterruptedRunHandler.RESUME) return false;
        var frame = context.frame();
        var projection = JournalProjection.read(log);
        if (projection.activeRuns().isEmpty()) return false;
        // UNKNOWN/NOT_FOUND are non-terminal but are exactly what settlement resolves; only a
        // genuinely pending execution (still running) must keep the previous recovery path.
        // Using the same predicate as settleWith keeps an installed InterruptedRunHandler from
        // being skipped silently when an interrupted run left an uncertain native call.
        if (frame.tools().stream()
                .anyMatch(
                        tool -> {
                            var state = tool.result().state();
                            return state != ExecutionState.UNKNOWN
                                    && state != ExecutionState.NOT_FOUND
                                    && !state.terminal();
                        })) return false;
        var settlement =
                interruptedRunHandler.decide(
                        new InterruptedRunHandler.InterruptedRun(
                                frame.definition().key(),
                                frame.definition(),
                                frame.turn(),
                                projection.activeRuns()));
        Objects.requireNonNull(
                settlement, "InterruptedRunHandler.decide must return a settlement, not null");
        if (settlement.isEmpty()) return false;
        settle(context, settlement.get().status(), settlement.get().reason());
        return true;
    }

    private void settleUnknown(HarnessContext context, List<String> pending, TurnStatus status) {
        settleWith(
                context,
                status,
                null,
                "unknown",
                "UNKNOWN",
                AgentScopeAdapter::unknownOutcome,
                false);
    }

    /** A terminal result for a call whose side effects cannot be confirmed. */
    private static ToolResultBlock unknownOutcome(ToolUseBlock call) {
        return ToolResultBlock.text(UNKNOWN_OUTCOME_WARNING)
                .withIdAndName(call.getId(), call.getName())
                .withState(ToolResultState.INTERRUPTED)
                .withExecutionDetails(
                        new ToolExecutionDetails(
                                "native", ToolExecutionDetails.Outcome.UNKNOWN, null, false));
    }

    private static void parkNativeToolOutcomes(
            HarnessContext context,
            BackendThreadJournal log,
            Set<String> pending,
            boolean evidenceExamined) {
        var frame = context.frame();
        long now = frame.now();
        var sorted = pending.stream().sorted().toList();
        var last = reconcilingWait(log, context.lease().turnId());
        boolean same = last != null && last.pending().equals(sorted);
        // Only an expired wait or freshly rejected evidence opens a new attempt: re-parks from
        // duplicate ticks refresh the deadline without fast-forwarding the bound.
        boolean expired = !same || now >= last.deadline();
        int attempt = !same ? 1 : expired || evidenceExamined ? last.attempt() + 1 : last.attempt();
        long startedAt = same ? last.startedAt() : now;
        long deadline = Math.addExact(now, UNKNOWN_PARK_MILLIS);
        var condition =
                new WaitCondition(WaitCondition.NATIVE_TOOL_RECONCILIATION, deadline, sorted);
        if (condition.equals(frame.turn().waiting())) return;
        var events =
                sorted.stream()
                        .map(
                                callId ->
                                        new EventInput(
                                                "native-outcome-unknown:"
                                                        + DurableJson.hash(
                                                                List.of(
                                                                        frame.turn().turnId(),
                                                                        callId)),
                                                "tool.call.updated",
                                                DurableJson.value(
                                                        Map.of(
                                                                "callId",
                                                                callId,
                                                                "status",
                                                                "UNKNOWN",
                                                                "reason",
                                                                "execution_outcome_unconfirmed"))))
                        .toList();
        // Marker and WAITING status share one transaction: a journal-only commit would clear the
        // wait, and a status-only commit would lose the attempt count on crash.
        var marker =
                new JournalEvent(
                        JournalEvent.SCHEMA_VERSION,
                        "wait-reconciling:" + context.lease().turnId() + ":" + attempt,
                        log.head().seq() + 1,
                        now,
                        DurableEventSchemas.WAIT_RECONCILING,
                        null,
                        context.lease().turnId(),
                        false,
                        JsonUtils.getJsonCodec()
                                .toJson(
                                        Map.of(
                                                "startedAt",
                                                startedAt,
                                                "attempt",
                                                attempt,
                                                "deadline",
                                                deadline,
                                                "pending",
                                                sorted)));
        context.commit(
                new Commit(
                        "native-outcome-wait:" + UUID.randomUUID(),
                        frame.turn().revision(),
                        frame.checkpoint(),
                        List.of(),
                        List.of(),
                        List.of(),
                        events,
                        TurnStatus.WAITING,
                        condition,
                        null,
                        null,
                        new JournalAppend(log.head().seq(), List.of(DurableJson.value(marker)))));
    }

    @Override
    public void settle(HarnessContext context, TurnStatus status, String error) {
        if (status != TurnStatus.CANCELLED
                && status != TurnStatus.FAILED
                && status != TurnStatus.INTERRUPTED)
            throw new IllegalArgumentException(
                    "Settlement requires FAILED, CANCELLED, or INTERRUPTED");
        String reason =
                status == TurnStatus.CANCELLED
                        ? "cancelled"
                        : status == TurnStatus.INTERRUPTED ? "interrupted" : "failed";
        settleWith(
                context,
                status,
                error,
                reason,
                status.name(),
                call ->
                        ToolResultBlock.text(
                                        "Tool did not execute because the Turn was " + reason + ".")
                                .withIdAndName(call.getId(), call.getName())
                                .withState(ToolResultState.INTERRUPTED),
                true);
    }

    private void settleWith(
            HarnessContext context,
            TurnStatus status,
            String error,
            String reason,
            String settlementLabel,
            java.util.function.Function<ToolUseBlock, ToolResultBlock> buildSynthetic,
            boolean resolveFirst) {
        var frame = context.frame();
        // UNKNOWN/NOT_FOUND are non-terminal by definition but are exactly what settlement
        // resolves: settleWith synthesizes an INTERRUPTED result for them. Only genuinely pending
        // executions (still running) must be reconciled before closing the Turn.
        if (frame.tools().stream()
                .anyMatch(
                        tool -> {
                            var state = tool.result().state();
                            return state != ExecutionState.UNKNOWN
                                    && state != ExecutionState.NOT_FOUND
                                    && !state.terminal();
                        }))
            throw new DurableException(
                    DurableException.Code.CONFLICT,
                    "External tool outcome requires reconciliation");
        var log =
                new BackendThreadJournal(
                        context, executors, bindings, thinking, replay, durableTools);
        var projection = JournalProjection.read(log);
        String turnId = context.lease().turnId();
        var thread = context.lease().thread();
        var executions =
                frame.tools().stream()
                        .collect(
                                Collectors.toMap(
                                        tool -> tool.request().call().callId(),
                                        Function.identity()));
        if (resolveFirst
                && projection.uncertainToolCalls().stream()
                        .anyMatch(id -> !executions.containsKey(id))) {
            projection = resolveNativeToolOutcomes(context, log, projection, status, false);
            if (projection == null) return;
            frame = context.frame();
        }
        var state = projection.restore();
        if (state == null)
            state =
                    AgentState.builder()
                            .userId(thread.session().namespace())
                            .sessionId(thread.session().sessionId())
                            .threadId(thread.threadId())
                            .build();
        var hooks = new ToolHookJournal(toolHooks, frame.definition(), turnId, log);
        hooks.normalizeRecovered(
                        state,
                        fact ->
                                log.append(
                                        turnId,
                                        List.of(
                                                Map.entry(
                                                        DurableEventSchemas.TOOL_NORMALIZED,
                                                        fact))))
                .block();
        var facts = new ArrayList<Map.Entry<String, Object>>();
        var calls = new LinkedHashMap<String, ToolUseBlock>();
        var responses = new LinkedHashMap<String, Signal>();
        var messages = state.contextMutable();
        // A crash between model/end(completed) and its state checkpoint leaves a committed model
        // response that was never applied to native state. Materialize it as an interrupted
        // assistant fact so the settled turn keeps the step and its tool request.
        String materializedRun =
                materializeUnappliedAssistant(
                        log, turnId, status, messages, facts, status != TurnStatus.SUCCEEDED);
        if (turnId.equals(projection.positionTurnId()))
            // Close every call the history still shows as unsettled, not only the newest
            // assistant message. A compaction replacement or a lost checkpoint can strand calls
            // in older messages, and the next Turn's model-input validation rejects the whole
            // history when even one of them has no result.
            calls.putAll(unsettledCalls(messages));
        var completed = new HashSet<String>();
        for (var message : messages)
            for (var result : message.getContentBlocks(ToolResultBlock.class))
                if (!result.isSuspended()) completed.add(result.getId());
        for (var request : ThreadInteractions.pending(log).values()) {
            if (!turnId.equals(request.turnId())) continue;
            var call =
                    JsonUtils.getJsonCodec()
                            .convertValue(request.data().get("call"), ToolUseBlock.class);
            calls.put(call.getId(), call);
            if ("external_execution".equals(request.data().get("kind"))
                    && !request.data().containsKey("phaseBinding")
                    && !executions.containsKey(call.getId())) {
                String signalKey = "interaction:" + request.data().get("requestId");
                frame.signals().stream()
                        .filter(signal -> signal.key().equals(signalKey))
                        .findFirst()
                        .ifPresent(signal -> responses.put(call.getId(), signal));
            }
            var phase = frame.toolPhases().get(call.getId());
            boolean resolved =
                    completed.contains(call.getId())
                            || executions.containsKey(call.getId())
                            || responses.containsKey(call.getId())
                            || phase != null && phase.result() != null;
            facts.add(
                    Map.entry(
                            "interaction/resolved",
                            Map.of(
                                    "requestId",
                                    request.data().get("requestId"),
                                    "kind",
                                    request.data().get("kind"),
                                    "status",
                                    resolved ? "resolved" : "cancelled")));
        }
        for (var call : calls.values()) {
            String callId = call.getId();
            if (completed.contains(callId)) continue;
            var execution = executions.get(callId);
            var response = responses.get(callId);
            ToolResultBlock result;
            var phase = frame.toolPhases().get(callId);
            var decided = phase == null ? null : phase.result();
            boolean synthetic = execution == null && response == null && decided == null;
            if (execution != null) {
                var provider = execution.result();
                result =
                        normalizeExternalResult(
                                log,
                                hooks,
                                turnId,
                                execution.request().executionId(),
                                call,
                                AgentScopeToolResults.convert(call, provider),
                                DurableJson.hash(provider));
            } else if (response != null || decided != null) {
                var value = decided == null ? response.value() : DurableJson.value(decided);
                result =
                        normalizeExternalResult(
                                log,
                                hooks,
                                turnId,
                                TransactionalSessionBackend.executionId(thread, turnId, callId),
                                call,
                                manualToolResult(call, value),
                                DurableJson.hash(value));
            } else {
                // A call that was dispatched may already have produced side effects. Settlement
                // cannot observe them, so it must not claim "did not execute": close it as UNKNOWN
                // and let the model verify. Only a call that never reached an executor is
                // guaranteed not to have run.
                boolean mayHaveExecuted =
                        projection.uncertainToolCalls().contains(callId)
                                || (execution != null && execution.dispatchAttempted());
                result = mayHaveExecuted ? unknownOutcome(call) : buildSynthetic.apply(call);
            }
            var message =
                    ToolResultMessage.builder()
                            .id("settled:" + DurableJson.hash(List.of(turnId, callId)))
                            .result(result)
                            .build();
            messages.add(message);
            facts.add(
                    Map.entry(
                            "tool/result",
                            synthetic
                                    ? Map.of(
                                            "message",
                                            message,
                                            "synthetic",
                                            true,
                                            "settlement",
                                            settlementLabel)
                                    : Map.of("message", message)));
        }
        for (int i = 0; i < messages.size(); i++) {
            var content = new ArrayList<ContentBlock>();
            for (var block : messages.get(i).getContent())
                content.add(
                        block instanceof ToolUseBlock call && calls.containsKey(call.getId())
                                ? call.withState(ToolCallState.FINISHED)
                                : block);
            messages.set(i, messages.get(i).withContent(content));
        }
        AgentScopeToolResults.joinCompletedBatch(messages);
        facts.add(
                Map.entry(
                        "state/checkpoint",
                        Map.of(
                                "stateJson",
                                state.toJson(),
                                "projectorVersion",
                                1,
                                "reason",
                                reason)));
        if (!projection.activeRuns().isEmpty() || !projection.uncertainToolCalls().isEmpty()) {
            // Every call this settlement closed — including native ones that only existed as
            // uncertain dispatch records — must be reported resolved, or the projection keeps
            // them uncertain and the next Turn parks on tools the previous Turn already settled.
            var resolved = new java.util.LinkedHashSet<String>(executions.keySet());
            resolved.addAll(calls.keySet());
            // Calls the projection still marks uncertain may have no message of their own in this
            // Turn's window. Settlement closes them anyway, so report every one: otherwise the
            // next Turn parks on the same stale ids forever.
            resolved.addAll(projection.uncertainToolCalls());
            facts.add(
                    Map.entry(
                            "recovery/applied",
                            Map.of(
                                    "interruptedRuns",
                                    projection.activeRuns(),
                                    "resolvedToolCallIds",
                                    resolved,
                                    "reason",
                                    reason)));
        }
        log.consuming(responses.values().stream().map(Signal::id).toList());
        log.append(turnId, facts, status, error, materializedRun);
    }

    /**
     * Tool calls the history still leaves without a result, across every assistant message.
     *
     * <p>{@link MessageUtils#pendingToolUseIds(List)} reports only the newest assistant message,
     * which is right for driving a live step but wrong for settlement: a compaction replacement or
     * a lost checkpoint can strand calls in older messages, and {@code
     * HarnessContextBuilder.validateToolPairs} rejects the whole history for any one of them.
     */
    static Map<String, ToolUseBlock> unsettledCalls(List<Msg> messages) {
        var calls = new LinkedHashMap<String, ToolUseBlock>();
        for (var message : messages)
            for (var call : message.getContentBlocks(ToolUseBlock.class))
                if (!call.isServerTool()) calls.put(call.getId(), call);
        for (var message : messages)
            for (var result : message.getContentBlocks(ToolResultBlock.class))
                calls.remove(result.getId());
        return calls;
    }

    /** State baselines that supersede every fact recorded before them. */
    private static final Set<String> STATE_BASELINES =
            Set.of("state/checkpoint", "state/initialized", "state/restored", "migration/baseline");

    /**
     * Model responses this Turn recorded after the newest state baseline. Anything older is already
     * represented by that baseline — including responses a compaction folded into a summary — and
     * must not be replayed as if it had never been applied.
     */
    static List<JournalEvent> unappliedModelEnds(Iterable<JournalEvent> events, String turnId) {
        var unapplied = new ArrayList<JournalEvent>();
        for (var event : events) {
            if (STATE_BASELINES.contains(event.type())) {
                unapplied.clear();
            } else if ("model/end".equals(event.type()) && turnId.equals(event.turnId())) {
                unapplied.add(event);
            }
        }
        return unapplied;
    }

    private static String materializeUnappliedAssistant(
            BackendThreadJournal log,
            String turnId,
            TurnStatus status,
            List<Msg> messages,
            List<Map.Entry<String, Object>> facts,
            boolean interrupted) {
        var known = new HashSet<String>();
        for (var message : messages) known.add(message.getId());
        String name = null;
        for (var message : messages)
            if (message.getRole() == io.agentscope.core.message.MsgRole.ASSISTANT
                    && message.getName() != null) name = message.getName();
        if (name == null) name = "assistant";
        long upper = log.head().seq();
        String materializedRun = null;
        for (var event :
                unappliedModelEnds(log.scanMetadata(log.recoveryPosition(), upper), turnId)) {
            var data = log.materialize(event).data();
            if (!"completed".equals(String.valueOf(data.get("status")))) continue;
            if (!(data.get(ModelCapture.OUTCOME) instanceof Map<?, ?> outcome)) continue;
            if (!(outcome.get("responses") instanceof List<?> responses)) continue;
            for (var raw : responses) {
                String responseId = null;
                List<io.agentscope.core.message.ContentBlock> blocks = null;
                List<?> rawBlocks = List.of();
                try {
                    if (!(raw instanceof Map<?, ?> response)) continue;
                    Object id = response.get("id");
                    responseId = id == null ? null : String.valueOf(id);
                    Object content = response.get("content");
                    if (content instanceof List<?> list) rawBlocks = list;
                    blocks =
                            content == null
                                    ? List.of()
                                    : JsonUtils.getJsonCodec()
                                            .convertValue(
                                                    content,
                                                    new com.fasterxml.jackson.core.type
                                                                    .TypeReference<
                                                            List<
                                                                    io.agentscope.core.message
                                                                            .ContentBlock>>() {});
                } catch (RuntimeException convertError) {
                    continue;
                }
                if (responseId == null || !known.add(responseId)) continue;
                if (blocks == null) blocks = List.of();
                if (blocks.isEmpty()) continue;
                var assistant =
                        io.agentscope.core.message.AssistantMessage.builder()
                                .id(responseId)
                                .name(name)
                                .content(blocks)
                                .metadata(
                                        interrupted
                                                ? Map.of(
                                                        "interrupted",
                                                        true,
                                                        "settlement",
                                                        status.name())
                                                : Map.of("settlement", status.name()))
                                .build();
                messages.add(assistant);
                var payload = new LinkedHashMap<String, Object>();
                payload.put("message", assistant);
                if (data.get("modelCallId") != null)
                    payload.put("modelCallId", String.valueOf(data.get("modelCallId")));
                if (data.get("stepId") instanceof String stepId) payload.put("stepId", stepId);
                facts.add(Map.entry("message/assistant", payload));
                // Store the raw frozen block maps: the commit path converts them exactly like
                // recorder-written facts, avoiding a lossy double round-trip.
                for (int i = 0; i < blocks.size() && i < rawBlocks.size(); i++) {
                    if (!(blocks.get(i) instanceof ToolUseBlock)) continue;
                    if (!(rawBlocks.get(i) instanceof Map<?, ?> block)) continue;
                    Object callId = block.get("id");
                    if (callId == null) continue;
                    facts.add(
                            Map.entry(
                                    "tool/requested",
                                    Map.of(
                                            "messageId",
                                            assistant.getId(),
                                            "toolCallId",
                                            String.valueOf(callId),
                                            "call",
                                            block)));
                }
                if (event.executionRunId() != null) materializedRun = event.executionRunId();
            }
        }
        return materializedRun;
    }
}
