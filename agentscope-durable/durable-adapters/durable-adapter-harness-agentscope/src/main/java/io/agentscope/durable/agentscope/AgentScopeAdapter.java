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
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.AgentExecutionHost;
import io.agentscope.core.agent.RunOutcome;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.journal.JournalProjection;
import io.agentscope.core.journal.ModelCallPolicy;
import io.agentscope.core.journal.ModelInvocation;
import io.agentscope.core.journal.ThreadInteractions;
import io.agentscope.core.journal.ThreadJournal;
import io.agentscope.core.journal.ThreadJournalStore;
import io.agentscope.core.journal.ThreadRecovery;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolCallState;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultMessage;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.ToolValidator;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.util.JsonSchemaUtils;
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
import io.agentscope.durable.DurableTypes.JournalAppend;
import io.agentscope.durable.DurableTypes.Signal;
import io.agentscope.durable.DurableTypes.ThreadBinding;
import io.agentscope.durable.DurableTypes.ThreadKey;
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
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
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

        Flux<AgentEvent> stream(List<Msg> input, JsonNode schema, RuntimeContext context);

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
    private final BiFunction<ThreadKey, String, Optional<JsonNode>> outputSchemaResolver;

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
                null);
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
            BiFunction<ThreadKey, String, Optional<JsonNode>> outputSchemaResolver) {
        this.outputSchemaResolver = outputSchemaResolver;
        this.durableTools = Map.copyOf(durableTools);
        this.replay = Map.copyOf(replay);
        this.modelCheck = modelCheck;
        this.thinking = Objects.requireNonNull(thinking);
        this.replyTimeout = replyTimeout;
        this.modelExecutions = modelExecutions;
        this.modelRoute = modelRoute;
        this.factory = factory;
        this.executors = Map.copyOf(executors);
        this.bindings = Map.copyOf(bindings);
        this.toolHooks = Objects.requireNonNull(toolHooks);
    }

    /**
     * Resolve a trusted JSON Schema for each turn, or return {@link Optional#empty()} for plain
     * output. Throw if a required schema cannot be loaded. The adapter journals the selection
     * before invoking the agent and reuses it on recovery. Resolution must be safe to retry until
     * that write succeeds. Both Harness and ReAct agents use their native structured call path.
     * Successful structured turns add {@code structuredOutput} and {@code schemaDigest} to the
     * result, without exposing other message metadata.
     */
    public AgentScopeAdapter withStructuredOutput(
            BiFunction<ThreadKey, String, Optional<JsonNode>> resolver) {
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
                Objects.requireNonNull(resolver));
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
                outputSchemaResolver);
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
                outputSchemaResolver);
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
                outputSchemaResolver);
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
                outputSchemaResolver);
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
                outputSchemaResolver);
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
        var frozen = ToolBinding.catalog(tools);
        return createHarness(factory, ToolBinding.routes(frozen.values()), frozen);
    }

    public static AgentScopeAdapter forReAct(
            Function<Binding, ReActAgent.Builder> factory, Map<String, String> executors) {
        return createReAct(factory, executors, Map.of());
    }

    private static AgentScopeAdapter createReAct(
            Function<Binding, ReActAgent.Builder> factory,
            Map<String, String> executors,
            Map<String, ToolBinding> bindings) {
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

                        public Flux<AgentEvent> stream(
                                List<Msg> input, JsonNode schema, RuntimeContext context) {
                            return schema == null
                                    ? agent.streamEvents(input, context)
                                    : agent.streamEvents(input, schema, context);
                        }

                        public void close() {
                            agent.close();
                        }
                    };
                },
                executors,
                bindings);
    }

    public static AgentScopeAdapter forHarness(
            Function<Binding, HarnessAgent.Builder> factory, Map<String, String> executors) {
        return createHarness(factory, executors, Map.of());
    }

    private static AgentScopeAdapter createHarness(
            Function<Binding, HarnessAgent.Builder> factory,
            Map<String, String> executors,
            Map<String, ToolBinding> bindings) {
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

                        public Flux<AgentEvent> stream(
                                List<Msg> input, JsonNode schema, RuntimeContext context) {
                            return schema == null
                                    ? agent.streamEvents(input, context)
                                    : agent.streamEvents(input, schema, context);
                        }

                        public void close() {
                            agent.close();
                        }
                    };
                },
                executors,
                bindings);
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
        var schema = log.outputSchema(outputSchemaResolver);
        var nativeCalls = new HashSet<String>();
        var dispatches = new ArrayList<NativeToolRecovery.Dispatch>();
        if (log.hasUnsettledNativeTools(turnId)) {
            var projection = JournalProjection.read(log);
            if (frame.signals().stream()
                    .anyMatch(
                            signal ->
                                    WaitCondition.NATIVE_TOOL_RECONCILIATION.equals(
                                            signal.key()))) {
                if (resolveNativeToolOutcomes(context, log, projection) == null) return;
            } else {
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
                    parkNativeToolOutcomes(context, nativeCalls);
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
        else if (completeInvocation(context, log, schema, false)) return;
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
                if (!nativeCalls.isEmpty()) parkNativeToolOutcomes(context, nativeCalls);
                return;
            }
            // A view fixed by the claim can recover without a separate native start commit.
            host.deferInvocationStart(workspace.pinInvocationWorkspace());
            agent.stream(List.copyOf(input), schema, runtimeContext).blockLast();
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
            parkNativeToolOutcomes(context, JournalProjection.read(log).uncertainToolCalls());
            return;
        }
        if (host.waitingForModel() != null) {
            waitFor(context, log, host.waitingForModel());
            return;
        }
        if (host.pending())
            throw new DurableException(
                    DurableException.Code.UNAVAILABLE, "Native finalization is incomplete");
        if (completeInvocation(context, log, schema, true)) return;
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
            HarnessContext context,
            BackendThreadJournal log,
            JsonNode schema,
            boolean continueIfPending) {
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
        var message = invocation.output();
        JsonNode output =
                DurableJson.value(
                        message == null
                                ? null
                                : AgentScopeMessages.output(
                                        message,
                                        log.messageId(turnId, message),
                                        log.savesThinking()));
        String error = succeeded ? null : outcome.reason();
        if (succeeded && schema != null) {
            var value =
                    message != null && message.hasStructuredData()
                            ? DurableJson.value(
                                    message.getMetadata()
                                            .get(MessageMetadataKeys.STRUCTURED_OUTPUT))
                            : null;
            String structuredError = null;
            if (value == null || value.isNull()) {
                structuredError = "Missing structured output";
            } else {
                String invalid =
                        ToolValidator.validateJsonOutput(
                                value, JsonSchemaUtils.generateSchemaFromJsonNode(schema));
                if (invalid != null) structuredError = "Invalid structured output: " + invalid;
            }
            if (structuredError != null) {
                succeeded = false;
                output = DurableJson.value(null);
                error = structuredError;
            } else {
                var result = (ObjectNode) output;
                result.set("structuredOutput", value);
                result.put("schemaDigest", DurableJson.hash(schema));
            }
        }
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
                            succeeded ? TurnStatus.SUCCEEDED : TurnStatus.FAILED,
                            null,
                            output,
                            error,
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
        var pending = projection.uncertainToolCalls();
        if (pending.isEmpty()) return projection;
        var frame = context.frame();
        var evidence =
                frame.signals().stream()
                        .filter(
                                signal ->
                                        WaitCondition.NATIVE_TOOL_RECONCILIATION.equals(
                                                signal.key()))
                        .findFirst();
        if (evidence.isEmpty()) {
            parkNativeToolOutcomes(context, pending);
            return null;
        }
        var signal = evidence.get();
        var reconciliation = matchNativeEvidence(signal, pending);
        if (reconciliation == null) {
            context.rejectNativeToolReconciliation(signal);
            parkNativeToolOutcomes(context, pending);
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

    private static void parkNativeToolOutcomes(HarnessContext context, Set<String> pending) {
        var frame = context.frame();
        var condition =
                new WaitCondition(
                        WaitCondition.NATIVE_TOOL_RECONCILIATION,
                        0,
                        pending.stream().sorted().toList());
        if (condition.equals(frame.turn().waiting())) return;
        var events =
                pending.stream()
                        .sorted()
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
                        null));
    }

    @Override
    public void settle(HarnessContext context, TurnStatus status, String error) {
        if (status != TurnStatus.CANCELLED && status != TurnStatus.FAILED)
            throw new IllegalArgumentException("Settlement requires FAILED or CANCELLED");
        String reason = status == TurnStatus.CANCELLED ? "cancelled" : "failed";
        var frame = context.frame();
        if (frame.tools().stream().anyMatch(tool -> !tool.result().state().terminal()))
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
        if (projection.uncertainToolCalls().stream().anyMatch(id -> !executions.containsKey(id))) {
            projection = resolveNativeToolOutcomes(context, log, projection);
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
        if (turnId.equals(projection.positionTurnId())) {
            var pending = MessageUtils.pendingToolUseIds(messages);
            var assistant = MessageUtils.lastAssistantMessage(messages);
            if (assistant != null)
                for (var call : assistant.getContentBlocks(ToolUseBlock.class))
                    if (pending.contains(call.getId())) calls.put(call.getId(), call);
        }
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
                result =
                        ToolResultBlock.text(
                                        phase != null
                                                ? "Tool stopped at phase "
                                                        + phase.phase()
                                                        + " because the Turn was "
                                                        + reason
                                                        + "."
                                                : "Tool did not execute because the Turn was "
                                                        + reason
                                                        + ".")
                                .withIdAndName(callId, call.getName())
                                .withState(ToolResultState.INTERRUPTED);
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
                                            status.name())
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
        if (!projection.activeRuns().isEmpty() || !projection.uncertainToolCalls().isEmpty())
            facts.add(
                    Map.entry(
                            "recovery/applied",
                            Map.of(
                                    "interruptedRuns",
                                    projection.activeRuns(),
                                    "resolvedToolCallIds",
                                    executions.keySet(),
                                    "reason",
                                    reason)));
        log.consuming(responses.values().stream().map(Signal::id).toList());
        log.append(turnId, facts, status, error);
    }
}
