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

import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.agentscope.core.tool.mcp.McpTool;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

/**
 * Manages MCP (Model Context Protocol) client registration and lifecycle.
 * Handles MCP client initialization, tool registration, and cleanup.
 */
class McpClientManager {

    private static final Logger logger = LoggerFactory.getLogger(McpClientManager.class);

    /** Tracks attempts and rollback bindings for one wrapper. */
    private static final class ClientClaim {
        private final McpClientWrapper wrapper;
        private final Object publicationLock = new Object();
        private final List<AgentTool> registeredTools = new ArrayList<>();
        private List<AgentTool> committedTools = List.of();
        private boolean completed;
        private int inFlight;
        private int activePublishers;

        private ClientClaim(McpClientWrapper wrapper) {
            this.wrapper = wrapper;
        }

        private synchronized void enter() {
            inFlight++;
        }

        private synchronized void enterPublish() {
            activePublishers++;
        }

        private synchronized void exitPublish(ToolRegistry registry) {
            activePublishers--;
            discardSupersededTools(registry);
        }

        private synchronized boolean isCompleted() {
            return completed;
        }

        private synchronized List<AgentTool> complete(List<AgentTool> activeTools) {
            completed = true;
            Set<AgentTool> active = Collections.newSetFromMap(new IdentityHashMap<>());
            active.addAll(activeTools);
            List<AgentTool> retired = new ArrayList<>();
            for (AgentTool tool : committedTools) {
                if (!active.contains(tool)) {
                    retired.add(tool);
                }
            }
            committedTools = List.copyOf(activeTools);
            return retired;
        }

        private synchronized boolean leave(ToolRegistry registry) {
            inFlight--;
            discardSupersededTools(registry);
            return !completed && inFlight == 0;
        }

        private synchronized void record(AgentTool tool, ToolRegistry registry) {
            registeredTools.add(tool);
            discardSupersededTools(registry);
        }

        private synchronized void recordRestored(AgentTool tool, ToolRegistry registry) {
            for (AgentTool existing : registeredTools) {
                if (existing == tool) {
                    discardSupersededTools(registry);
                    return;
                }
            }
            registeredTools.add(tool);
            discardSupersededTools(registry);
        }

        private synchronized List<AgentTool> drainTools() {
            List<AgentTool> tools = new ArrayList<>(registeredTools);
            tools.addAll(committedTools);
            registeredTools.clear();
            committedTools = List.of();
            return tools;
        }

        private void discardSupersededTools(ToolRegistry registry) {
            // Active attempts or publishers may still need older bindings for rollback.
            if (inFlight == 0 && activePublishers == 0) {
                registeredTools.removeIf(tool -> registry.getTool(tool.getName()) != tool);
            }
        }
    }

    record DisplacedBinding(
            RegisteredToolFunction registration,
            ToolGroupManager.GroupTransition groupTransition) {}

    private record PublishedBinding(AgentTool published, DisplacedBinding displaced) {}

    private static final class RegistrationAttempt {
        private final ClientClaim claim;
        private final List<PublishedBinding> bindings = new ArrayList<>();
        private boolean succeeded;
        private volatile boolean aborted;

        private RegistrationAttempt(ClientClaim claim) {
            this.claim = claim;
        }

        private synchronized boolean canStartPublish() {
            return !aborted && !succeeded;
        }

        private boolean isAborted() {
            return aborted;
        }

        private synchronized void record(PublishedBinding binding) {
            bindings.add(binding);
        }

        private synchronized List<AgentTool> markSucceeded() {
            if (aborted) {
                return null;
            }
            succeeded = true;
            Map<String, AgentTool> liveByName = new LinkedHashMap<>();
            for (PublishedBinding binding : bindings) {
                liveByName.put(binding.published().getName(), binding.published());
            }
            return new ArrayList<>(liveByName.values());
        }

        private synchronized void abort() {
            if (!succeeded) {
                aborted = true;
            }
        }

        private synchronized List<PublishedBinding> drainAbortedBindings() {
            if (!aborted || succeeded) {
                return null;
            }
            List<PublishedBinding> snapshot = new ArrayList<>(bindings);
            bindings.clear();
            return snapshot;
        }
    }

    private record RegistrationOptions(
            List<String> enableTools,
            List<String> disableTools,
            String groupName,
            Map<String, Map<String, Object>> presetParametersMapping,
            String toolNamePrefix,
            Boolean propagateMetaOverride,
            Map<String, Boolean> toolPropagateMetaOverrides) {

        private Map<String, Object> presetParameters(String toolName) {
            return presetParametersMapping == null ? null : presetParametersMapping.get(toolName);
        }

        private boolean propagateMeta(String toolName) {
            Boolean perTool =
                    toolPropagateMetaOverrides == null
                            ? null
                            : toolPropagateMetaOverrides.get(toolName);
            return perTool != null
                    ? perTool
                    : propagateMetaOverride == null || propagateMetaOverride;
        }
    }

    private final Map<String, ClientClaim> mcpClients = new ConcurrentHashMap<>();
    private final ToolRegistry toolRegistry;
    private final ToolGroupManager groupManager;
    private final McpToolRegistrar toolRegistrar;

    /**
     * Callback interface for tool registration.
     */
    @FunctionalInterface
    interface ToolRegistrationCallback {
        void registerAgentToolWithMcpClient(
                AgentTool tool,
                String groupName,
                String mcpClientName,
                Map<String, Object> presetParameters);
    }

    @FunctionalInterface
    interface McpToolRegistrar {
        void register(
                AgentTool tool,
                String groupName,
                String mcpClientName,
                Map<String, Object> presetParameters,
                BooleanSupplier canPublish,
                AtomicReference<DisplacedBinding> displacedOut);
    }

    McpClientManager(
            ToolRegistry toolRegistry,
            ToolGroupManager groupManager,
            ToolRegistrationCallback registrationCallback) {
        this(
                toolRegistry,
                groupManager,
                (tool, groupName, mcpClientName, presetParameters, canPublish, displacedOut) -> {
                    displacedOut.set(
                            new DisplacedBinding(
                                    toolRegistry.getRegisteredTool(tool.getName()),
                                    ToolGroupManager.GroupTransition.NONE));
                    registrationCallback.registerAgentToolWithMcpClient(
                            tool, groupName, mcpClientName, presetParameters);
                });
    }

    McpClientManager(
            ToolRegistry toolRegistry,
            ToolGroupManager groupManager,
            McpToolRegistrar toolRegistrar) {
        this.toolRegistry = toolRegistry;
        this.groupManager = groupManager;
        this.toolRegistrar = toolRegistrar;
    }

    /**
     * Registers an MCP client and all its tools.
     *
     * @param mcpClientWrapper the MCP client wrapper
     * @return Mono that completes when registration is finished
     */
    Mono<Void> registerMcpClient(McpClientWrapper mcpClientWrapper) {
        return registerMcpClient(mcpClientWrapper, null, null, null);
    }

    /**
     * Registers an MCP client with tool filtering.
     *
     * @param mcpClientWrapper the MCP client wrapper
     * @param enableTools list of tool names to enable (null means enable all)
     * @return Mono that completes when registration is finished
     */
    Mono<Void> registerMcpClient(McpClientWrapper mcpClientWrapper, List<String> enableTools) {
        return registerMcpClient(mcpClientWrapper, enableTools, null, null);
    }

    /**
     * Registers an MCP client with tool filtering.
     *
     * @param mcpClientWrapper the MCP client wrapper
     * @param enableTools list of tool names to enable (null means enable all)
     * @param disableTools list of tool names to disable (null means disable none)
     * @return Mono that completes when registration is finished
     */
    Mono<Void> registerMcpClient(
            McpClientWrapper mcpClientWrapper,
            List<String> enableTools,
            List<String> disableTools) {
        return registerMcpClient(mcpClientWrapper, enableTools, disableTools, null);
    }

    /**
     * Registers an MCP client with tool filtering and group assignment.
     *
     * @param mcpClientWrapper the MCP client wrapper
     * @param enableTools list of tool names to enable (null means enable all)
     * @param disableTools list of tool names to disable (null means disable none)
     * @param groupName the group name to assign MCP tools to
     * @return Mono that completes when registration is finished
     */
    Mono<Void> registerMcpClient(
            McpClientWrapper mcpClientWrapper,
            List<String> enableTools,
            List<String> disableTools,
            String groupName) {
        return registerMcpClient(mcpClientWrapper, enableTools, disableTools, groupName, null);
    }

    /**
     * Registers an MCP client with tool filtering, group assignment, and preset parameters.
     *
     * @param mcpClientWrapper the MCP client wrapper
     * @param enableTools list of tool names to enable (null means enable all)
     * @param disableTools list of tool names to disable (null means disable none)
     * @param groupName the group name to assign MCP tools to
     * @param presetParametersMapping map from tool name to preset parameters for that tool
     * @return Mono that completes when registration is finished
     */
    Mono<Void> registerMcpClient(
            McpClientWrapper mcpClientWrapper,
            List<String> enableTools,
            List<String> disableTools,
            String groupName,
            Map<String, Map<String, Object>> presetParametersMapping) {
        return registerMcpClient(
                mcpClientWrapper,
                enableTools,
                disableTools,
                groupName,
                presetParametersMapping,
                "");
    }

    Mono<Void> registerMcpClient(
            McpClientWrapper mcpClientWrapper,
            List<String> enableTools,
            List<String> disableTools,
            String groupName,
            Map<String, Map<String, Object>> presetParametersMapping,
            String toolNamePrefix) {
        return registerMcpClient(
                mcpClientWrapper,
                enableTools,
                disableTools,
                groupName,
                presetParametersMapping,
                toolNamePrefix,
                null);
    }

    /**
     * Registers an MCP client with full control over tool filtering, grouping, preset parameters,
     * naming and metadata propagation.
     *
     * @param mcpClientWrapper the MCP client wrapper
     * @param enableTools list of tool names to enable (null means enable all)
     * @param disableTools list of tool names to disable (null means disable none)
     * @param groupName the group name to assign MCP tools to
     * @param presetParametersMapping map from tool name to preset parameters for that tool
     * @param toolNamePrefix optional namespace prefix for model-facing tool names
     * @param propagateMetaOverride registration-level default for metadata propagation on the
     *     registered tools; {@code null} means {@code true} (the connection-level switch on the
     *     wrapper is still applied live at call time)
     * @return Mono that completes when registration is finished
     */
    Mono<Void> registerMcpClient(
            McpClientWrapper mcpClientWrapper,
            List<String> enableTools,
            List<String> disableTools,
            String groupName,
            Map<String, Map<String, Object>> presetParametersMapping,
            String toolNamePrefix,
            Boolean propagateMetaOverride) {
        return registerMcpClient(
                mcpClientWrapper,
                enableTools,
                disableTools,
                groupName,
                presetParametersMapping,
                toolNamePrefix,
                propagateMetaOverride,
                null);
    }

    /**
     * Registers an MCP client with full control over tool filtering, grouping, preset parameters,
     * naming and per-tool metadata propagation.
     *
     * @param mcpClientWrapper the MCP client wrapper
     * @param enableTools list of tool names to enable (null means enable all)
     * @param disableTools list of tool names to disable (null means disable none)
     * @param groupName the group name to assign MCP tools to
     * @param presetParametersMapping map from tool name to preset parameters for that tool
     * @param toolNamePrefix optional namespace prefix for model-facing tool names
     * @param propagateMetaOverride registration-level default for metadata propagation on the
     *     registered tools; {@code null} means {@code true}
     * @param toolPropagateMetaOverrides per-tool metadata propagation overrides keyed by the
     *     remote MCP tool name (before any {@code toolNamePrefix}); an entry wins over
     *     {@code propagateMetaOverride}. Keys that do not match a tool that is actually
     *     registered from this client (unknown name, remote rename, or filtered out by
     *     {@code enableTools}/{@code disableTools}) fail the registration with an
     *     {@link IllegalArgumentException} so a silencing override is never lost silently
     *
     * <p>Client names are reserved on subscription. A distinct wrapper cannot reuse a tracked
     * name; the same wrapper may refresh its tools. The last unsuccessful attempt releases a
     * claim only if no attempt has succeeded. Released or removed claims roll back their own
     * bindings by identity, including writes that finish after cancellation.
     *
     * @return Mono that completes when registration is finished
     */
    Mono<Void> registerMcpClient(
            McpClientWrapper mcpClientWrapper,
            List<String> enableTools,
            List<String> disableTools,
            String groupName,
            Map<String, Map<String, Object>> presetParametersMapping,
            String toolNamePrefix,
            Boolean propagateMetaOverride,
            Map<String, Boolean> toolPropagateMetaOverrides) {
        if (mcpClientWrapper == null) {
            return Mono.error(new IllegalArgumentException("MCP client wrapper cannot be null"));
        }

        // Validate group exists if specified
        if (groupName != null) {
            try {
                groupManager.validateGroupExists(groupName);
            } catch (IllegalArgumentException e) {
                return Mono.error(e);
            }
        }

        RegistrationOptions options =
                new RegistrationOptions(
                        enableTools,
                        disableTools,
                        groupName,
                        presetParametersMapping,
                        toolNamePrefix,
                        propagateMetaOverride,
                        toolPropagateMetaOverrides);
        // Release failed claims before downstream recovery reuses the name.
        return Mono.using(
                () -> new RegistrationAttempt(admitClientName(mcpClientWrapper)),
                attempt -> registerClient(attempt, options),
                this::finishAttempt,
                true);
    }

    private Mono<Void> registerClient(RegistrationAttempt attempt, RegistrationOptions options) {
        McpClientWrapper wrapper = attempt.claim.wrapper;
        logger.info("Registering MCP client: {}", wrapper.getName());
        return Mono.defer(wrapper::initialize)
                .then(Mono.defer(wrapper::listTools))
                .switchIfEmpty(
                        Mono.error(
                                () ->
                                        new IllegalStateException(
                                                "MCP client '"
                                                        + wrapper.getName()
                                                        + "' listTools() completed without a tool"
                                                        + " list")))
                .doOnNext(tools -> publishAndCommit(attempt, tools, options))
                .then()
                .doOnError(
                        error ->
                                logger.error(
                                        "Failed to register MCP client: {}",
                                        wrapper.getName(),
                                        error));
    }

    private void publishAndCommit(
            RegistrationAttempt attempt, List<McpSchema.Tool> tools, RegistrationOptions options) {
        ClientClaim claim = attempt.claim;
        String clientName = claim.wrapper.getName();
        synchronized (claim.publicationLock) {
            if (!attempt.canStartPublish()) {
                return;
            }
            claim.enterPublish();
            try {
                validateMetadataOverrides(tools, options, clientName);
                for (McpSchema.Tool remoteTool : tools) {
                    if (attempt.isAborted()) {
                        break;
                    }
                    if (shouldRegisterTool(
                            remoteTool.name(), options.enableTools(), options.disableTools())) {
                        registerTool(attempt, remoteTool, options);
                    }
                }
                if (!attempt.isAborted()) {
                    completeRegistration(attempt);
                }
            } catch (Throwable error) {
                attempt.abort();
                throw error;
            } finally {
                try {
                    List<PublishedBinding> rollback = attempt.drainAbortedBindings();
                    if (rollback != null) {
                        for (int i = rollback.size() - 1; i >= 0; i--) {
                            rollbackBinding(claim, rollback.get(i));
                        }
                    }
                } finally {
                    claim.exitPublish(toolRegistry);
                    if (mcpClients.get(clientName) != claim) {
                        claim.drainTools().forEach(this::removeToolBinding);
                    }
                }
            }
        }
    }

    private void validateMetadataOverrides(
            List<McpSchema.Tool> tools, RegistrationOptions options, String clientName) {
        if (options.toolPropagateMetaOverrides() == null
                || options.toolPropagateMetaOverrides().isEmpty()) {
            return;
        }
        Set<String> selectedNames =
                tools.stream()
                        .map(McpSchema.Tool::name)
                        .filter(
                                name ->
                                        shouldRegisterTool(
                                                name,
                                                options.enableTools(),
                                                options.disableTools()))
                        .collect(Collectors.toSet());
        Set<String> unknown = new TreeSet<>(options.toolPropagateMetaOverrides().keySet());
        unknown.removeAll(selectedNames);
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException(
                    "Unknown MCP tool(s) in propagateMeta override for client '"
                            + clientName
                            + "': "
                            + unknown);
        }
    }

    private void registerTool(
            RegistrationAttempt attempt, McpSchema.Tool remoteTool, RegistrationOptions options) {
        ClientClaim claim = attempt.claim;
        String clientName = claim.wrapper.getName();
        if (attempt.isAborted() || mcpClients.get(clientName) != claim) {
            throw new IllegalStateException(
                    "MCP client '"
                            + clientName
                            + "' was removed or replaced while its registration was in flight");
        }
        Map<String, Object> presetParameters = options.presetParameters(remoteTool.name());
        McpTool tool = createTool(claim.wrapper, remoteTool, options, presetParameters);
        AtomicReference<DisplacedBinding> displacedRef = new AtomicReference<>();
        logger.debug(
                "Registering MCP tool: {} from client {} into group {}",
                remoteTool.name(),
                clientName,
                options.groupName());
        try {
            toolRegistrar.register(
                    tool,
                    options.groupName(),
                    clientName,
                    presetParameters,
                    () -> !attempt.isAborted() && mcpClients.get(clientName) == claim,
                    displacedRef);
        } finally {
            // A callback may publish before throwing or finish after cancellation cleanup.
            claim.record(tool, toolRegistry);
            attempt.record(new PublishedBinding(tool, displacedRef.get()));
            if (mcpClients.get(clientName) != claim) {
                removeToolBinding(tool);
            }
        }
    }

    private McpTool createTool(
            McpClientWrapper wrapper,
            McpSchema.Tool remoteTool,
            RegistrationOptions options,
            Map<String, Object> presetParameters) {
        boolean readOnly =
                remoteTool.annotations() != null
                        && Boolean.TRUE.equals(remoteTool.annotations().readOnlyHint());
        McpTool tool =
                new McpTool(
                        options.toolNamePrefix() + remoteTool.name(),
                        remoteTool.name(),
                        remoteTool.description() == null ? "" : remoteTool.description(),
                        McpTool.convertMcpSchemaToParameters(
                                remoteTool.inputSchema(),
                                presetParameters == null
                                        ? Collections.emptySet()
                                        : presetParameters.keySet()),
                        remoteTool.outputSchema() == null
                                ? null
                                : new LinkedHashMap<>(remoteTool.outputSchema()),
                        wrapper,
                        null, // Preset arguments are applied by RegisteredToolFunction.
                        wrapper.getName(),
                        readOnly,
                        McpTool.resolveDisplayTitle(remoteTool));
        // The wrapper's connection-wide switch remains effective on every invocation.
        tool.setPropagateMeta(options.propagateMeta(remoteTool.name()));
        return tool;
    }

    private ClientClaim admitClientName(McpClientWrapper wrapper) {
        return mcpClients.compute(
                wrapper.getName(),
                (name, existing) -> {
                    if (existing != null && existing.wrapper != wrapper) {
                        throw new IllegalStateException(
                                "MCP client name '"
                                        + name
                                        + "' is already registered by a different MCP client"
                                        + " wrapper. Call removeMcpClient(\""
                                        + name
                                        + "\") first, or register the new client under a distinct"
                                        + " name.");
                    }
                    ClientClaim claim = existing == null ? new ClientClaim(wrapper) : existing;
                    claim.enter();
                    return claim;
                });
    }

    private void completeRegistration(RegistrationAttempt attempt) {
        ClientClaim claim = attempt.claim;
        List<AgentTool> retired = new ArrayList<>();
        AtomicBoolean committed = new AtomicBoolean();
        mcpClients.computeIfPresent(
                claim.wrapper.getName(),
                (name, current) -> {
                    if (current == claim) {
                        List<AgentTool> activeTools = attempt.markSucceeded();
                        if (activeTools != null) {
                            retired.addAll(claim.complete(activeTools));
                            committed.set(true);
                        }
                    }
                    return current;
                });
        if (committed.get()) {
            retired.forEach(this::removeToolBinding);
            logger.info("MCP client '{}' registered successfully", claim.wrapper.getName());
        } else {
            attempt.abort();
        }
    }

    private void finishAttempt(RegistrationAttempt attempt) {
        ClientClaim claim = attempt.claim;
        attempt.abort();
        AtomicBoolean released = new AtomicBoolean();
        ClientClaim tracked =
                mcpClients.compute(
                        claim.wrapper.getName(),
                        (name, current) -> {
                            boolean shouldRelease = claim.leave(toolRegistry);
                            if (current == claim && shouldRelease) {
                                released.set(true);
                                return null;
                            }
                            return current;
                        });
        if (tracked != claim) {
            claim.drainTools().forEach(this::removeToolBinding);
        }
        // A stateless registration owns only its subscription. Other toolkits and direct
        // callers may still be using the same wrapper.
        if (released.get() && !claim.wrapper.isStateless()) {
            try {
                claim.wrapper.close();
            } catch (RuntimeException cleanupError) {
                logger.debug(
                        "Failed to close MCP client '{}' after a failed registration",
                        claim.wrapper.getName(),
                        cleanupError);
            }
        }
    }

    private void rollbackBinding(ClientClaim claim, PublishedBinding binding) {
        String clientName = claim.wrapper.getName();
        AgentTool tool = binding.published();
        DisplacedBinding displaced = binding.displaced();
        if (claim.isCompleted()
                && mcpClients.get(clientName) == claim
                && displaced != null
                && displaced.registration() != null
                && displaced.registration().getTool() instanceof McpTool previousMcp
                && tool instanceof McpTool currentMcp
                && previousMcp.isFromSameSource(currentMcp)) {
            String toolName = tool.getName();
            ToolGroupManager.GroupTransition transition = displaced.groupTransition();
            RegisteredToolFunction restored = displaced.registration().copy();
            boolean replaced;
            synchronized (ToolGroupManager.lockFor(groupManager)) {
                replaced =
                        toolRegistry.replaceToolIfSame(
                                toolName,
                                tool,
                                restored,
                                () -> {
                                    if (mcpClients.get(clientName) != claim) {
                                        groupManager.removeToolFromAllGroups(toolName);
                                        return false;
                                    }
                                    return groupManager.rollbackRegistrationGroup(
                                            toolName, transition);
                                });
            }
            if (replaced) {
                if (mcpClients.get(clientName) != claim) {
                    removeToolBinding(restored.getTool());
                } else {
                    claim.recordRestored(restored.getTool(), toolRegistry);
                }
                return;
            }
        }
        removeToolBinding(tool);
    }

    private void removeToolBinding(AgentTool tool) {
        boolean removed;
        synchronized (ToolGroupManager.lockFor(groupManager)) {
            removed =
                    toolRegistry.removeToolIfSame(
                            tool.getName(),
                            tool,
                            () -> groupManager.removeToolFromAllGroups(tool.getName()));
        }
        if (removed) {
            logger.debug("Removed MCP tool: {}", tool.getName());
        }
    }

    /**
     * Removes an MCP client and all its tools.
     *
     * <p>Remove and re-register operations for one name must be sequenced by the caller.
     * Removing an in-flight registration is supported; any late writes are rolled back.
     *
     * @param mcpClientName the name of the MCP client to remove
     * @return Mono that completes when removal is finished
     */
    Mono<Void> removeMcpClient(String mcpClientName) {
        ClientClaim claim = mcpClients.remove(mcpClientName);
        McpClientWrapper wrapper = claim == null ? null : claim.wrapper;
        if (wrapper == null) {
            logger.warn("MCP client not found: {}", mcpClientName);
            return Mono.empty();
        }

        logger.info("Removing MCP client: {}", mcpClientName);

        removeToolsOfClient(mcpClientName);
        claim.drainTools().forEach(this::removeToolBinding);

        return Mono.fromRunnable(wrapper::close)
                .then()
                .doOnSuccess(
                        v -> logger.info("MCP client '{}' removed successfully", mcpClientName));
    }

    /** Removes current client bindings and their group memberships. */
    private void removeToolsOfClient(String mcpClientName) {
        List<AgentTool> toolsToRemove =
                toolRegistry.getAllRegisteredTools().values().stream()
                        .filter(reg -> mcpClientName.equals(reg.getMcpClientName()))
                        .map(RegisteredToolFunction::getTool)
                        .collect(Collectors.toList());
        toolsToRemove.forEach(this::removeToolBinding);
    }

    /**
     * Gets all registered MCP client names.
     *
     * <p>Includes registrations in flight. Await registration completion before using the tools.
     *
     * @return set of MCP client names, never null but may be empty
     */
    Set<String> getMcpClientNames() {
        return new HashSet<>(mcpClients.keySet());
    }

    /**
     * Gets an MCP client wrapper by name.
     *
     * <p>The returned wrapper may belong to an in-flight registration (see
     * {@link #getMcpClientNames()}) — it is not guaranteed initialized or fully registered.
     *
     * @param name the MCP client name
     * @return the MCP client wrapper, or null if not found
     */
    McpClientWrapper getMcpClient(String name) {
        ClientClaim claim = mcpClients.get(name);
        return claim == null ? null : claim.wrapper;
    }

    /**
     * Determines if a tool should be registered based on enable/disable lists.
     *
     * @param toolName the tool name
     * @param enableTools list of tools to enable (null means all), takes precedence over disableTools
     * @param disableTools list of tools to disable (null means none)
     * @return true if the tool should be registered
     */
    private boolean shouldRegisterTool(
            String toolName, List<String> enableTools, List<String> disableTools) {
        // Default: register all tools
        boolean result = true;

        if (disableTools != null && !disableTools.isEmpty()) {
            result = !disableTools.contains(toolName);
        }

        if (enableTools != null && !enableTools.isEmpty()) {
            result = enableTools.contains(toolName);
        }

        return result;
    }
}
