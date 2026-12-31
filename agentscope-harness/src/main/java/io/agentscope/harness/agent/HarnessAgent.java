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
package io.agentscope.harness.agent;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.AgentBase;
import io.agentscope.core.agent.AgentRun;
import io.agentscope.core.agent.CapabilityResolver;
import io.agentscope.core.agent.CapabilitySurface;
import io.agentscope.core.agent.Event;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.StreamOptions;
import io.agentscope.core.agent.ThreadKey;
import io.agentscope.core.agent.config.FailoverListener;
import io.agentscope.core.agent.config.ModelConfig;
import io.agentscope.core.agent.config.ReactConfig;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.journal.JournalProjection;
import io.agentscope.core.journal.ThreadHistory;
import io.agentscope.core.journal.ThreadJournal;
import io.agentscope.core.journal.ThreadJournalStore;
import io.agentscope.core.journal.ThreadRecovery;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.TaskReminderMiddleware;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelRegistry;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.shutdown.GracefulShutdownMiddleware;
import io.agentscope.core.skill.repository.AgentSkillRepository;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.ConflictPolicy;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.state.JsonFileAgentStateStore;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.ToolExecutionContext;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.builtin.RequirementTools;
import io.agentscope.harness.agent.artifact.ArtifactDeliveryTarget;
import io.agentscope.harness.agent.context.ContextPolicy;
import io.agentscope.harness.agent.context.ContextSelectionPolicy;
import io.agentscope.harness.agent.context.ContextSource;
import io.agentscope.harness.agent.context.ContextSourceOptions;
import io.agentscope.harness.agent.context.ContextSources;
import io.agentscope.harness.agent.context.HarnessContextBuilder;
import io.agentscope.harness.agent.context.LearnedContextWindows;
import io.agentscope.harness.agent.context.TaskContextOptions;
import io.agentscope.harness.agent.coordination.LocalPeriodicGate;
import io.agentscope.harness.agent.coordination.PeriodicGate;
import io.agentscope.harness.agent.coordination.StoreBackedPeriodicGate;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.CompositeFilesystem;
import io.agentscope.harness.agent.filesystem.OverlayFilesystem;
import io.agentscope.harness.agent.filesystem.RoutedSandboxFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystemWithShell;
import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.remote.store.NamespaceFactory;
import io.agentscope.harness.agent.filesystem.sandbox.AbstractSandboxFilesystem;
import io.agentscope.harness.agent.filesystem.sandbox.SandboxBackedFilesystem;
import io.agentscope.harness.agent.filesystem.spec.LocalFilesystemSpec;
import io.agentscope.harness.agent.filesystem.spec.RemoteFilesystemSpec;
import io.agentscope.harness.agent.filesystem.spec.SandboxFilesystemSpec;
import io.agentscope.harness.agent.filesystem.util.FilesystemUtils;
import io.agentscope.harness.agent.gateway.HarnessGateway;
import io.agentscope.harness.agent.gateway.SubagentGatewayBridge;
import io.agentscope.harness.agent.gateway.channel.Channel;
import io.agentscope.harness.agent.gateway.channel.OutboundAddress;
import io.agentscope.harness.agent.journal.WorkspaceThreadJournalStore;
import io.agentscope.harness.agent.memory.MemoryConfig;
import io.agentscope.harness.agent.memory.MemoryConsolidator;
import io.agentscope.harness.agent.memory.MemoryFlushManager;
import io.agentscope.harness.agent.memory.compaction.CompactContextTool;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.memory.compaction.ToolResultEvictionConfig;
import io.agentscope.harness.agent.middleware.AgentTraceMiddleware;
import io.agentscope.harness.agent.middleware.AsyncToolMiddleware;
import io.agentscope.harness.agent.middleware.AtPathExpansionMiddleware;
import io.agentscope.harness.agent.middleware.CompactionMiddleware;
import io.agentscope.harness.agent.middleware.ContextConventionsMiddleware;
import io.agentscope.harness.agent.middleware.DynamicSubagentsMiddleware;
import io.agentscope.harness.agent.middleware.HarnessRuntimeMiddleware;
import io.agentscope.harness.agent.middleware.HarnessSkillMiddleware;
import io.agentscope.harness.agent.middleware.InboxMiddleware;
import io.agentscope.harness.agent.middleware.MemoryFlushMiddleware;
import io.agentscope.harness.agent.middleware.MemoryMaintenanceMiddleware;
import io.agentscope.harness.agent.middleware.SandboxLifecycleMiddleware;
import io.agentscope.harness.agent.middleware.SubagentEntry;
import io.agentscope.harness.agent.middleware.SubagentsMiddleware;
import io.agentscope.harness.agent.middleware.TeamsMiddleware;
import io.agentscope.harness.agent.middleware.ToolResultEvictionMiddleware;
import io.agentscope.harness.agent.middleware.WorkspaceContextMiddleware;
import io.agentscope.harness.agent.observation.StateStoreActionObserver;
import io.agentscope.harness.agent.sandbox.InProcessSandboxExecutionGuard;
import io.agentscope.harness.agent.sandbox.SandboxContext;
import io.agentscope.harness.agent.sandbox.SandboxExecutionGuard;
import io.agentscope.harness.agent.sandbox.SandboxManager;
import io.agentscope.harness.agent.sandbox.SessionSandboxStateStore;
import io.agentscope.harness.agent.skill.WorkspaceSkillRepository;
import io.agentscope.harness.agent.skill.curator.RejectAllGate;
import io.agentscope.harness.agent.skill.curator.SkillAuditLog;
import io.agentscope.harness.agent.skill.curator.SkillCurator;
import io.agentscope.harness.agent.skill.curator.SkillCuratorConfig;
import io.agentscope.harness.agent.skill.curator.SkillPromoter;
import io.agentscope.harness.agent.skill.curator.SkillPromotionGate;
import io.agentscope.harness.agent.skill.curator.SkillUsageStore;
import io.agentscope.harness.agent.skill.curator.SkillVisibilityFilter;
import io.agentscope.harness.agent.skill.runtime.ShellPathPolicy;
import io.agentscope.harness.agent.subagent.AsyncSubagent;
import io.agentscope.harness.agent.subagent.DefaultAgentManager;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import io.agentscope.harness.agent.subagent.SubagentExecution;
import io.agentscope.harness.agent.subagent.SubagentFactory;
import io.agentscope.harness.agent.subagent.task.TaskRepository;
import io.agentscope.harness.agent.subagent.task.WorkspaceTaskRepository;
import io.agentscope.harness.agent.tool.ArtifactDeliveryTool;
import io.agentscope.harness.agent.tool.FilesystemTool;
import io.agentscope.harness.agent.tool.MemoryGetTool;
import io.agentscope.harness.agent.tool.MemorySaveTool;
import io.agentscope.harness.agent.tool.MemorySearchTool;
import io.agentscope.harness.agent.tool.PlanModeTools;
import io.agentscope.harness.agent.tool.ProposeSkillTool;
import io.agentscope.harness.agent.tool.ShellExecuteTool;
import io.agentscope.harness.agent.tool.SkillManageConfig;
import io.agentscope.harness.agent.tool.SkillManageTool;
import io.agentscope.harness.agent.tool.ThreadHistoryTool;
import io.agentscope.harness.agent.tool.WebTools;
import io.agentscope.harness.agent.tools.McpServerRegistrar;
import io.agentscope.harness.agent.tools.McpServerRegistrationListener;
import io.agentscope.harness.agent.tools.ToolFilter;
import io.agentscope.harness.agent.tools.ToolsConfig;
import io.agentscope.harness.agent.tools.ToolsConfigLoader;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import io.agentscope.harness.agent.workspace.WorkspacePathNormalizer;
import io.agentscope.harness.agent.workspace.plan.PlanModeManager;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * HarnessAgent is the user-facing harness API that wraps a {@link ReActAgent} with workspace /
 * filesystem / sandbox / subagent / skill / plan-mode / MCP orchestration.
 *
 * <p>Use {@link #builder()} to configure. For plain ReAct usage without any of the above, use
 * {@link ReActAgent#builder()} directly.
 *
 * <p>Capabilities added on top of the inner {@link ReActAgent}:
 *
 * <ul>
 *   <li>Workspace-based context loading (AGENTS.md, MEMORY.md, KNOWLEDGE.md)</li>
 *   <li>Pluggable file-system backend (local, sandbox, remote/composite)</li>
 *   <li>Subagent orchestration via {@code task} / {@code task_output} tools (sync + background)</li>
 *   <li>Skill loading via {@link AgentSkillRepository}, including the self-learning loop</li>
 *   <li>Memory flush + message offload before context compression</li>
 *   <li>Workspace-managed {@code tools.json} (MCP servers + allow/deny filter)</li>
 *   <li>Plan mode (read-only design phase) with {@code plan_enter}/{@code plan_write}/{@code plan_exit} tools</li>
 *   <li>Context-overflow emergency compaction via {@link CompactionMiddleware}</li>
 * </ul>
 *
 * <p><b>Thread Safety:</b> {@code HarnessAgent} is stateless between calls and safe to use as a
 * singleton serving multiple users/sessions concurrently. Each {@code call()} uses the
 * {@link io.agentscope.core.agent.RuntimeContext}'s {@code (userId, sessionId)} to isolate state.
 * Calls targeting the same session are serialized automatically; different sessions run in parallel.
 */
public class HarnessAgent implements Agent, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(HarnessAgent.class);

    /** Records framework-owned bindings for construction-time copies; no runtime hooks. */
    private record HarnessToolBindings(Map<String, AgentTool> tools)
            implements HarnessRuntimeMiddleware {
        @Override
        public Set<ExtensionPoint> activePoints() {
            return Set.of();
        }
    }

    private final ReActAgent delegate;
    private final String namespaceAgentId;
    private final WorkspaceManager workspaceManager;
    private final BiFunction<String, String, WorkspaceManager> workspaceFactory;
    private final SandboxContext defaultSandboxContext;
    private final CompactionMiddleware compactionHook;
    private final SandboxLifecycleMiddleware sandboxLifecycleMw;

    /** Per-user grant resolver; {@code null} = no trimming at the harness layer. */
    private final CapabilityResolver capabilityResolver;

    private final List<AgentSkillRepository> skillRepositories;
    private final PlanModeManager planModeManager;
    // Skill self-learning — null unless enableSkillManageTool / enableSkillCurator.
    private final SkillPromoter skillPromoter;
    private final SkillUsageStore skillUsageStore;
    private final SkillCurator skillCurator;
    private final SkillAuditLog skillAuditLog;
    private final Toolkit ownedMcpToolkit;

    /** The subagent middleware (either SubagentsMiddleware or DynamicSubagentsMiddleware). */
    private final Object subagentMiddleware;

    /**
     * Distributed storage store, retained so the lazily-created gateway can build a durable
     * {@link io.agentscope.harness.agent.gateway.SubagentRegistry} for cross-node exposed-subagent
     * recovery. {@code null} for purely local deployments.
     */
    private final DistributedStore distributedStore;

    private final WorkspacePathNormalizer pathNormalizer;

    /** Lazily created internal gateway for {@link #channel}. */
    private volatile HarnessGateway internalGateway;

    private HarnessAgent(
            ReActAgent delegate,
            String namespaceAgentId,
            WorkspaceManager workspaceManager,
            BiFunction<String, String, WorkspaceManager> workspaceFactory,
            SandboxContext defaultSandboxContext,
            CompactionMiddleware compactionHook,
            SandboxLifecycleMiddleware sandboxLifecycleMw,
            CapabilityResolver capabilityResolver,
            List<AgentSkillRepository> skillRepositories,
            PlanModeManager planModeManager,
            SkillPromoter skillPromoter,
            SkillUsageStore skillUsageStore,
            SkillCurator skillCurator,
            SkillAuditLog skillAuditLog,
            Object subagentMiddleware,
            DistributedStore distributedStore,
            WorkspacePathNormalizer pathNormalizer,
            Toolkit ownedMcpToolkit) {
        this.delegate = delegate;
        this.namespaceAgentId = namespaceAgentId;
        this.ownedMcpToolkit = ownedMcpToolkit;
        this.workspaceManager = workspaceManager;
        this.workspaceFactory = workspaceFactory;
        this.defaultSandboxContext = defaultSandboxContext;
        this.compactionHook = compactionHook;
        this.sandboxLifecycleMw = sandboxLifecycleMw;
        this.capabilityResolver = capabilityResolver;
        this.skillRepositories =
                skillRepositories != null ? List.copyOf(skillRepositories) : List.of();
        this.planModeManager = planModeManager;
        this.skillPromoter = skillPromoter;
        this.skillUsageStore = skillUsageStore;
        this.skillCurator = skillCurator;
        this.skillAuditLog = skillAuditLog;
        this.subagentMiddleware = subagentMiddleware;
        this.distributedStore = distributedStore;
        this.pathNormalizer = pathNormalizer;
    }

    public ThreadKey threadKey(RuntimeContext context) {
        return delegate.threadKey(ensureSessionDefaults(context));
    }

    public ThreadJournal threadJournal(RuntimeContext context) {
        return delegate.threadJournal(ensureSessionDefaults(context));
    }

    public JournalProjection inspectThread(RuntimeContext context) {
        return JournalProjection.read(threadJournal(context));
    }

    public ThreadHistory.Transcript threadTranscript(RuntimeContext context) {
        return ThreadHistory.transcript(threadJournal(context));
    }

    public void reconcileToolOutcomes(
            RuntimeContext context, Map<String, ToolResultBlock> outcomes, String reason) {
        ThreadRecovery.reconcile(threadJournal(context), outcomes, reason);
    }

    /** Returns the workspace manager bound to this agent, or {@code null} if not configured. */
    public WorkspaceManager getWorkspaceManager() {
        return workspaceManager;
    }

    /**
     * Returns a {@link WorkspaceManager} view whose filesystem and namespace are bound to the
     * given {@code (userId, sessionId)} for the duration of the returned view's IO. Unlike
     * {@link #getWorkspaceManager()}, this does not mutate any shared state on this agent — so it
     * is safe to call concurrently from per-request controllers without racing with active chats.
     */
    public WorkspaceManager workspaceFor(String userId, String sessionId) {
        if (workspaceFactory == null) {
            return workspaceManager;
        }
        return workspaceFactory.apply(userId, sessionId);
    }

    /** Returns the {@link CompactionMiddleware} instance if compaction was configured, or {@code null}. */
    public CompactionMiddleware getCompactionHook() {
        return compactionHook;
    }

    /**
     * Returns the ordered list of {@link AgentSkillRepository} instances bound to this agent (low
     * to high priority).
     */
    public List<AgentSkillRepository> getSkillRepositories() {
        return skillRepositories;
    }

    /** Access to the sidecar telemetry store. Null when {@code enableSkillManageTool}
     * was not configured. */
    public SkillUsageStore getSkillUsageStore() {
        return skillUsageStore;
    }

    /**
     * Query the audit log for a given UTC day. Pass {@code null} for "today". Returns an empty
     * list when the audit log is not configured (no {@code enableSkillManageTool} call).
     */
    public List<SkillAuditLog.Entry> queryAudit(
            String dayUtc, java.util.function.Predicate<SkillAuditLog.Entry> filter) {
        if (skillAuditLog == null) {
            return List.of();
        }
        return skillAuditLog.query(dayUtc, filter);
    }

    /**
     * Force-run the skill curator immediately, bypassing the idle-and-interval gate. Returns
     * a {@code Mono} that emits {@code null} when the curator is not configured.
     */
    public Mono<SkillCurator.CuratorRunReport> runCuratorOnce() {
        if (skillCurator == null) {
            return Mono.empty();
        }
        return Mono.fromCallable(() -> skillCurator.runOnce(null));
    }

    /**
     * Promote a draft skill for the explicitly supplied request context.
     *
     * <p>Callers promoting skills outside an active {@code call(...)} must use this overload when
     * the workspace is user- or session-scoped so the draft is resolved and moved within the
     * correct namespace.
     */
    public Mono<SkillPromoter.PromotionResult> promoteSkill(
            String name, String reviewerId, RuntimeContext ctx) {
        if (skillPromoter == null) {
            return Mono.just(
                    SkillPromoter.PromotionResult.invalid(
                            "skill promoter not configured; call"
                                    + " enableSkillManageTool(...) on the builder"));
        }
        return skillPromoter.promote(name, reviewerId, ctx);
    }

    /**
     * Enters plan mode for the session identified by the given {@link RuntimeContext}.
     * The change is persisted so the next {@code call} on that session sees it.
     */
    public void enterPlanMode(RuntimeContext ctx) {
        delegate.updateAgentState(
                ensureSessionDefaults(ctx),
                "plan_mode_entered",
                state -> {
                    if (planModeManager != null) planModeManager.enter(state);
                    else state.getPlanModeContext().setPlanActive(true);
                });
    }

    /** Exits plan mode for the session identified by the given {@link RuntimeContext}. */
    public void exitPlanMode(RuntimeContext ctx) {
        delegate.updateAgentState(
                ensureSessionDefaults(ctx),
                "plan_mode_exited",
                state -> {
                    if (planModeManager != null) planModeManager.exit(state);
                    else state.getPlanModeContext().setPlanActive(false);
                });
    }

    /** @return whether plan mode is active for the session identified by the given {@link RuntimeContext}. */
    public boolean isPlanModeActive(RuntimeContext ctx) {
        return delegate.getAgentState(ensureSessionDefaults(ctx))
                .getPlanModeContext()
                .isPlanActive();
    }

    /**
     * Clears the model-visible conversation context for the session identified by {@code ctx}.
     *
     * <p>The session identity and non-conversation state are preserved. The next call starts with
     * an empty conversation context. This method does not cancel an in-flight call.
     *
     * @param ctx runtime context identifying the session
     */
    public void clearContext(RuntimeContext ctx) {
        delegate.clearContext(ctx);
    }

    /**
     * Clears the model-visible conversation context for one {@code (userId, sessionId)} session.
     *
     * <p>The session identity and non-conversation state are preserved. The next call starts with
     * an empty conversation context. This method does not cancel an in-flight call.
     *
     * @param userId user identity for the slot ({@code null} = anonymous / single-tenant)
     * @param sessionId session identity; {@code null} or blank uses the default session id
     */
    public void clearContext(String userId, String sessionId) {
        delegate.clearContext(userId, sessionId);
    }

    /**
     * Clears all locally cached per-session state and permission engines held by the wrapped
     * {@link ReActAgent}. Persisted state in the configured {@link AgentStateStore} is preserved.
     */
    public void clearStateCache() {
        delegate.clearStateCache();
    }

    /**
     * Clears the locally cached state and permission engine for the session identified by
     * {@code ctx}. Persisted state in the configured {@link AgentStateStore} is preserved.
     *
     * @param ctx runtime context identifying the session
     */
    public void clearStateCache(RuntimeContext ctx) {
        delegate.clearStateCache(ctx);
    }

    /**
     * Clears the locally cached state and permission engine for one {@code (userId, sessionId)}
     * slot. Persisted state in the configured {@link AgentStateStore} is preserved.
     *
     * @param userId user identity for the slot ({@code null} = anonymous / single-tenant)
     * @param sessionId session identity; {@code null} or blank uses the default session id
     */
    public void clearStateCache(String userId, String sessionId) {
        delegate.clearStateCache(userId, sessionId);
    }

    /**
     * Enters plan mode for the given {@code (userId, sessionId)} session, independent of which slot
     * is currently active. The change is persisted so the next {@code call} on that session sees
     * it.
     */
    public void enterPlanMode(String userId, String sessionId) {
        enterPlanMode(RuntimeContext.builder().userId(userId).sessionId(sessionId).build());
    }

    /** Exits plan mode for the given {@code (userId, sessionId)} session and persists the change. */
    public void exitPlanMode(String userId, String sessionId) {
        exitPlanMode(RuntimeContext.builder().userId(userId).sessionId(sessionId).build());
    }

    /** @return whether plan mode is active for the given {@code (userId, sessionId)} session. */
    public boolean isPlanModeActive(String userId, String sessionId) {
        AgentState s = delegate.getAgentState(userId, sessionId);
        return s.getPlanModeContext().isPlanActive();
    }

    /**
     * Switches the {@link io.agentscope.core.permission.PermissionMode} for the session identified
     * by the given {@link RuntimeContext} at runtime. See
     * {@link ReActAgent#setPermissionMode(String, String, io.agentscope.core.permission.PermissionMode)}.
     */
    public void setPermissionMode(
            RuntimeContext ctx, io.agentscope.core.permission.PermissionMode mode) {
        delegate.setPermissionMode(ctx, mode);
    }

    /**
     * Switches the {@link io.agentscope.core.permission.PermissionMode} for the given
     * {@code (userId, sessionId)} session at runtime, preserving configured rules and rebuilding
     * the cached permission engine.
     */
    public void setPermissionMode(
            String userId, String sessionId, io.agentscope.core.permission.PermissionMode mode) {
        delegate.setPermissionMode(userId, sessionId, mode);
    }

    /** @return the current permission mode for the given {@code (userId, sessionId)} session. */
    public io.agentscope.core.permission.PermissionMode getPermissionMode(
            String userId, String sessionId) {
        return delegate.getPermissionMode(userId, sessionId);
    }

    /**
     * Replaces the permission context (mode and rules) for the given {@code (userId, sessionId)}
     * session at runtime. See
     * {@link ReActAgent#replacePermissionContext(String, String, PermissionContextState)}.
     */
    public void replacePermissionContext(
            String userId, String sessionId, PermissionContextState permissionContext) {
        delegate.replacePermissionContext(userId, sessionId, permissionContext);
    }

    @Override
    public void close() {
        try {
            // Drain fire-and-forget memory flush/maintenance so async memory/*.md writes do not
            // race with resource cleanup (e.g., temp workspace deletion in tests).
            io.agentscope.harness.agent.memory.MemoryBackgroundTasks.awaitQuiescence(
                    5, java.util.concurrent.TimeUnit.SECONDS);
            try {
                shutdownTaskRepository();
            } finally {
                closeOwnedAgentSpawnTool();
            }
        } finally {
            try {
                ownedMcpToolkit.closeMcpClients();
            } finally {
                delegate.close();
            }
        }
    }

    private void shutdownTaskRepository() {
        TaskRepository taskRepo = null;
        if (subagentMiddleware instanceof SubagentsMiddleware sm) {
            taskRepo = sm.getTaskRepository();
        } else if (subagentMiddleware instanceof DynamicSubagentsMiddleware dsm) {
            taskRepo = dsm.getTaskRepository();
        }
        if (taskRepo != null) {
            taskRepo.shutdown();
        }
    }

    private void closeOwnedAgentSpawnTool() {
        if (subagentMiddleware instanceof SubagentsMiddleware sm) {
            sm.closeOwnedAgentSpawnTool();
        } else if (subagentMiddleware instanceof DynamicSubagentsMiddleware dsm) {
            dsm.closeOwnedAgentSpawnTool();
        }
    }

    // ==================== Agent interface delegation ====================

    /** Returns the wrapped {@link ReActAgent}. */
    public ReActAgent getDelegate() {
        return delegate;
    }

    public Model getModel() {
        return delegate.getModel();
    }

    public int getMaxIters() {
        return delegate.getMaxIters();
    }

    public int getMaxIncompleteTaskContinuations() {
        return delegate.getMaxIncompleteTaskContinuations();
    }

    public AgentStateStore getStateStore() {
        return delegate.getStateStore();
    }

    public ConflictPolicy getConflictPolicy() {
        return delegate.getConflictPolicy();
    }

    /**
     * The distributed store configured on this agent, or {@code null} for local
     * deployments. Exposed so {@link io.agentscope.harness.agent.gateway.GatewayBootstrap} can build
     * a durable {@link io.agentscope.harness.agent.gateway.SubagentRegistry} for exposed-subagent
     * recovery.
     */
    public DistributedStore getDistributedStore() {
        return distributedStore;
    }

    /**
     * The internal {@link io.agentscope.harness.agent.subagent.DefaultAgentManager} able to
     * re-materialize this agent's subagents, or {@code null} when none is owned (e.g. session-mode
     * external subagent tool). Used to wire a gateway materializer for cross-node recovery.
     */
    public io.agentscope.harness.agent.subagent.DefaultAgentManager getSubagentAgentManager() {
        if (subagentMiddleware instanceof SubagentsMiddleware sm) {
            return sm.getAgentManager();
        }
        if (subagentMiddleware instanceof DynamicSubagentsMiddleware dm) {
            return dm.getAgentManager();
        }
        return null;
    }

    /** Reloads dynamic declarations in the target parent Session before host-owned recovery. */
    public DefaultAgentManager getSubagentAgentManager(RuntimeContext context) {
        if (subagentMiddleware instanceof DynamicSubagentsMiddleware dynamic)
            return dynamic.refreshAgentManager(ensureSessionDefaults(context));
        return getSubagentAgentManager();
    }

    /**
     * Background subagent {@link TaskRepository} owned by the subagent middleware, or {@code null}
     * when subagents are not configured.
     */
    public TaskRepository getTaskRepository() {
        if (subagentMiddleware instanceof SubagentsMiddleware sm) {
            return sm.getTaskRepository();
        }
        if (subagentMiddleware instanceof DynamicSubagentsMiddleware dsm) {
            return dsm.getTaskRepository();
        }
        return null;
    }

    /** @see ReActAgent#getDefaultSessionId() */
    public String getDefaultSessionId() {
        return delegate.getDefaultSessionId();
    }

    /**
     * @deprecated Use {@link #getDelegate()}{@code .getAgentState(RuntimeContext)} or
     *     {@code .getAgentState(String, String)} with explicit session identity.
     */
    @Deprecated
    @Override
    public AgentState getAgentState() {
        return delegate.getAgentState();
    }

    @Override
    public String getName() {
        return delegate.getName();
    }

    @Override
    public String getAgentId() {
        return delegate.getAgentId();
    }

    /**
     * Returns the resolved agent id used by Harness storage and background wakeups.
     *
     * <p>This is the configured {@link Builder#agentId(String)}, or the agent name when unset. It
     * can differ from {@link #getAgentId()}, which may be a generated UUID.
     */
    public String getNamespaceAgentId() {
        return namespaceAgentId;
    }

    @Override
    public String getDescription() {
        return delegate.getDescription();
    }

    @Override
    public void interrupt() {
        delegate.interrupt();
    }

    @Override
    public void interrupt(Msg msg) {
        delegate.interrupt(msg);
    }

    /**
     * Interrupts the in-flight call for the session identified by {@code ctx}.
     *
     * @param ctx runtime context identifying the session to interrupt
     */
    public void interrupt(RuntimeContext ctx) {
        delegate.interrupt(ctx);
    }

    /**
     * Interrupts the in-flight call for the session identified by {@code ctx} with an associated
     * user message.
     *
     * @param ctx runtime context identifying the session to interrupt
     * @param msg optional user message to attach to the interrupt signal
     */
    public void interrupt(RuntimeContext ctx, Msg msg) {
        delegate.interrupt(ctx, msg);
    }

    /**
     * Interrupts the in-flight call for a specific {@code (userId, sessionId)} session.
     *
     * @param userId user identity for the slot ({@code null} = anonymous / single-tenant)
     * @param sessionId session identity; {@code null} or blank uses the default session id
     */
    public void interrupt(String userId, String sessionId) {
        delegate.interrupt(userId, sessionId);
    }

    /**
     * Interrupts the in-flight call for a specific {@code (userId, sessionId)} session with an
     * associated user message.
     */
    public void interrupt(String userId, String sessionId, Msg msg) {
        delegate.interrupt(userId, sessionId, msg);
    }

    // -----------------------------------------------------------------
    //  Channel / Gateway
    // -----------------------------------------------------------------

    /**
     * Returns a channel bound to this agent's internal gateway. The gateway is created lazily on
     * the first call and this agent is registered as the sole (main) agent.
     *
     * <p>Typical usage in a Spring controller:
     * <pre>{@code
     * HarnessAgent agent = HarnessAgent.builder()...build();
     * ChatUiChannel chat = agent.channel(ChatUiChannel.perPeer());
     *
     * // in controller
     * chat.send("user-123", "hello");
     * }</pre>
     *
     * @param channel the channel instance to bind (e.g. {@code ChatUiChannel.perPeer()})
     * @param <T> the channel type
     * @return the same channel instance, now wired to this agent's gateway
     */
    public <T extends Channel> T channel(T channel) {
        ensureGateway();
        channel.init(internalGateway);
        return channel;
    }

    /**
     * Returns the internal gateway backing {@link #channel}. Creates it lazily if not yet
     * initialized. Exposed for advanced usage (e.g. direct {@code runSubagent} calls).
     */
    public HarnessGateway gateway() {
        ensureGateway();
        return internalGateway;
    }

    private synchronized void ensureGateway() {
        if (internalGateway != null) {
            return;
        }
        HarnessGateway gw = HarnessGateway.create();
        gw.bindMainAgent(this);

        SubagentGatewayBridge bridge =
                new SubagentGatewayBridge() {
                    @Override
                    public ExposeResult expose(
                            String agentId,
                            String sessionId,
                            Agent agent,
                            OutboundAddress replyTo) {
                        return expose(agentId, sessionId, agent, replyTo, null);
                    }

                    @Override
                    public ExposeResult expose(
                            String agentId,
                            String sessionId,
                            Agent agent,
                            OutboundAddress replyTo,
                            RuntimeContext context) {
                        String subagentId =
                                gw.exposeSubagent(
                                        agentId,
                                        sessionId,
                                        agent,
                                        replyTo,
                                        context != null ? context.getUserId() : null);
                        return new ExposeResult(subagentId);
                    }

                    @Override
                    public boolean revokeBySessionId(String sessionId) {
                        return gw.revokeSubagentsBySession(sessionId);
                    }
                };
        io.agentscope.harness.agent.subagent.DefaultAgentManager agentManager = null;
        if (subagentMiddleware instanceof SubagentsMiddleware sm) {
            sm.setGatewayBridge(bridge);
            agentManager = sm.getAgentManager();
        } else if (subagentMiddleware instanceof DynamicSubagentsMiddleware dm) {
            dm.setGatewayBridge(bridge);
            agentManager = dm.getAgentManager();
        }

        // Wire exposed-subagent recovery: a materializer rebuilds the agent on any node, and a
        // durable registry (when a distributed store is present) makes the subagentId resolvable
        // beyond this process. Without these, exposure stays in-process (legacy behaviour).
        if (agentManager != null) {
            gw.setSubagentMaterializer(
                    (agentId, rc) -> {
                        DefaultAgentManager scoped = getSubagentAgentManager(rc);
                        return scoped.createAgentIfPresent(agentId, rc);
                    });
        }
        if (distributedStore != null) {
            gw.setSubagentRegistry(
                    new io.agentscope.harness.agent.gateway.StoreBackedSubagentRegistry(
                            distributedStore.baseStore()));
            gw.setBaseStore(distributedStore.baseStore());
            io.agentscope.harness.agent.gateway.SessionTurnGate turnGate =
                    distributedStore.sessionTurnGate();
            if (turnGate != null) {
                gw.setSessionTurnGate(turnGate);
            }
        }

        this.internalGateway = gw;
    }

    /**
     * @deprecated Use {@link #call(List, RuntimeContext)} with explicit runtime context.
     */
    @Deprecated(since = "2.2.0")
    @Override
    public Mono<Msg> call(List<Msg> msgs) {
        return wrappedCall(RuntimeContext.empty(), eff -> delegate.call(msgs, eff));
    }

    /**
     * @deprecated Use {@link #call(List, Class, RuntimeContext)} with explicit runtime context.
     */
    @Deprecated(since = "2.2.0")
    @Override
    public Mono<Msg> call(List<Msg> msgs, Class<?> structuredModel) {
        return wrappedCall(
                RuntimeContext.empty(), eff -> delegate.call(msgs, structuredModel, eff));
    }

    /**
     * @deprecated Use {@link #call(List, JsonNode, RuntimeContext)} with explicit runtime context.
     */
    @Deprecated(since = "2.2.0")
    @Override
    public Mono<Msg> call(List<Msg> msgs, JsonNode schema) {
        return wrappedCall(RuntimeContext.empty(), eff -> delegate.call(msgs, schema, eff));
    }

    public Mono<Msg> call(Msg msg, RuntimeContext ctx) {
        return call(List.of(msg), ctx);
    }

    /**
     * Calls the agent with a plain text input and per-call {@link RuntimeContext}.
     *
     * @param text input text (wrapped into a {@link UserMessage})
     * @param ctx  per-call runtime context
     * @return response message
     */
    public Mono<Msg> call(String text, RuntimeContext ctx) {
        return call(new UserMessage(text), ctx);
    }

    /**
     * Calls the agent with a plain text input, structured output class, and per-call
     * {@link RuntimeContext}.
     *
     * @param text           input text (wrapped into a {@link UserMessage})
     * @param structuredModel class defining the expected structure
     * @param ctx             runtime context to propagate into the call
     * @return response message with structured data in metadata
     */
    public Mono<Msg> call(String text, Class<?> structuredModel, RuntimeContext ctx) {
        return call(List.of(new UserMessage(text)), structuredModel, ctx);
    }

    /**
     * Calls the agent with a plain text input, structured output JSON schema, and per-call
     * {@link RuntimeContext}.
     *
     * @param text  input text (wrapped into a {@link UserMessage})
     * @param schema JSON schema defining the expected structure
     * @param ctx   runtime context to propagate into the call
     * @return response message with structured data in metadata
     */
    public Mono<Msg> call(String text, JsonNode schema, RuntimeContext ctx) {
        return call(List.of(new UserMessage(text)), schema, ctx);
    }

    public Mono<Msg> call(List<Msg> msgs, RuntimeContext ctx) {
        RuntimeContext effective =
                ensureSessionDefaults(ctx != null ? ctx : RuntimeContext.empty());
        return wrappedCall(effective, eff -> delegate.call(msgs, eff));
    }

    public Mono<Msg> call(List<Msg> msgs, Class<?> structuredModel, RuntimeContext ctx) {
        RuntimeContext effective =
                ensureSessionDefaults(ctx != null ? ctx : RuntimeContext.empty());
        return wrappedCall(effective, eff -> delegate.call(msgs, structuredModel, eff));
    }

    public Mono<Msg> call(List<Msg> msgs, JsonNode schema, RuntimeContext ctx) {
        RuntimeContext effective =
                ensureSessionDefaults(ctx != null ? ctx : RuntimeContext.empty());
        return wrappedCall(effective, eff -> delegate.call(msgs, schema, eff));
    }

    /**
     * @deprecated since 2.0.0, for removal. Use {@link #streamEvents(List)} for the fine-grained
     *     {@code AgentEvent} stream that aligns with Python 2.0's {@code agent.reply_stream()}.
     */
    @Deprecated(since = "2.0.0", forRemoval = true)
    @Override
    public Flux<Event> stream(List<Msg> msgs, StreamOptions options) {
        return wrappedStream(RuntimeContext.empty(), eff -> delegate.stream(msgs, options, eff));
    }

    /**
     * @deprecated since 2.0.0, for removal. Use {@link #streamEvents(List)} for the fine-grained
     *     {@code AgentEvent} stream.
     */
    @Deprecated(since = "2.0.0", forRemoval = true)
    @Override
    public Flux<Event> stream(List<Msg> msgs, StreamOptions options, Class<?> structuredModel) {
        return wrappedStream(
                RuntimeContext.empty(),
                eff -> delegate.stream(msgs, options, structuredModel, eff));
    }

    /**
     * @deprecated since 2.0.0, for removal. Use {@link #streamEvents(List)} for the fine-grained
     *     {@code AgentEvent} stream.
     */
    @Deprecated(since = "2.0.0", forRemoval = true)
    @Override
    public Flux<Event> stream(List<Msg> msgs, StreamOptions options, JsonNode schema) {
        return wrappedStream(
                RuntimeContext.empty(), eff -> delegate.stream(msgs, options, schema, eff));
    }

    /**
     * @deprecated since 2.0.0, for removal. Use {@link #streamEvents(Msg, RuntimeContext)}.
     */
    @Deprecated(since = "2.0.0", forRemoval = true)
    public Flux<Event> stream(Msg msg, RuntimeContext ctx) {
        return stream(List.of(msg), StreamOptions.defaults(), ctx);
    }

    /**
     * @deprecated since 2.0.0, for removal. Use {@link #streamEvents(List, RuntimeContext)}.
     */
    @Deprecated(since = "2.0.0", forRemoval = true)
    public Flux<Event> stream(List<Msg> msgs, RuntimeContext ctx) {
        return stream(msgs, StreamOptions.defaults(), ctx);
    }

    /**
     * @deprecated since 2.0.0, for removal. Use {@link #streamEvents(List, RuntimeContext)}.
     */
    @Deprecated(since = "2.0.0", forRemoval = true)
    public Flux<Event> stream(List<Msg> msgs, StreamOptions options, RuntimeContext ctx) {
        RuntimeContext effective =
                ensureSessionDefaults(ctx != null ? ctx : RuntimeContext.empty());
        return wrappedStream(effective, eff -> delegate.stream(msgs, options, eff));
    }

    /**
     * @deprecated since 2.0.0, for removal. Use {@link #streamEvents(List, RuntimeContext)}.
     */
    @Deprecated(since = "2.0.0", forRemoval = true)
    public Flux<Event> stream(
            List<Msg> msgs, StreamOptions options, Class<?> structuredModel, RuntimeContext ctx) {
        RuntimeContext effective =
                ensureSessionDefaults(ctx != null ? ctx : RuntimeContext.empty());
        return wrappedStream(
                effective, eff -> delegate.stream(msgs, options, structuredModel, eff));
    }

    /**
     * @deprecated since 2.0.0, for removal. Use {@link #streamEvents(List, RuntimeContext)}.
     */
    @Deprecated(since = "2.0.0", forRemoval = true)
    public Flux<Event> stream(
            List<Msg> msgs, StreamOptions options, JsonNode schema, RuntimeContext ctx) {
        RuntimeContext effective =
                ensureSessionDefaults(ctx != null ? ctx : RuntimeContext.empty());
        return wrappedStream(effective, eff -> delegate.stream(msgs, options, schema, eff));
    }

    /**
     * Prepare a cancellable execution covering the complete harness/sandbox lifecycle. Adopts the
     * context's runId when supplied; otherwise allocates an identity for the handle. The invocation
     * context receives that identity when execution starts. A null context uses an empty request
     * context with the default Thread.
     *
     * <p>Sandbox acquisition is blocking work scheduled off the subscriber thread. The returned
     * run therefore remains {@link AgentRun.Status#QUEUED} while it acquires a sandbox and changes
     * to {@link AgentRun.Status#RUNNING} when the delegate lifecycle is admitted.
     */
    public AgentRun<AgentEvent> prepareRun(List<Msg> msgs, RuntimeContext ctx) {
        RuntimeContext source = ctx != null ? ctx : RuntimeContext.empty();
        return AgentRun.create(getAgentId(), source.getRunId(), () -> streamEvents(msgs, source));
    }

    /**
     * Prepare a cancellable reply execution covering the complete harness/sandbox lifecycle.
     * Adopts the context's runId when supplied; otherwise allocates an identity for the handle.
     * The invocation context receives it when execution starts. A null context uses an empty
     * request context with the default Thread.
     * Sandbox acquisition follows the same lifecycle as {@link #prepareRun(List, RuntimeContext)}.
     */
    public AgentRun<Msg> prepareCall(List<Msg> msgs, RuntimeContext ctx) {
        RuntimeContext source = ctx != null ? ctx : RuntimeContext.empty();
        return AgentRun.create(getAgentId(), source.getRunId(), () -> call(msgs, source));
    }

    // ==================== streamEvents (AgentEvent — v2 aligned) ====================

    /**
     * @deprecated Use {@link #streamEvents(Msg, RuntimeContext)} with explicit runtime context.
     */
    @Deprecated(since = "2.2.0")
    public Flux<AgentEvent> streamEvents(Msg msg) {
        return streamEvents(List.of(msg), RuntimeContext.empty());
    }

    /**
     * @deprecated Use {@link #streamEvents(List, RuntimeContext)} with explicit runtime context.
     */
    @Deprecated(since = "2.2.0")
    public Flux<AgentEvent> streamEvents(List<Msg> msgs) {
        return streamEvents(msgs, RuntimeContext.empty());
    }

    /**
     * Stream fine-grained {@link AgentEvent}s for a single message with a caller-supplied
     * {@link RuntimeContext}.
     *
     * @param msg input message
     * @param ctx runtime context to propagate into the call
     * @return event stream covering the full agent invocation lifecycle
     */
    public Flux<AgentEvent> streamEvents(Msg msg, RuntimeContext ctx) {
        return streamEvents(List.of(msg), ctx);
    }

    /**
     * Stream fine-grained {@link AgentEvent}s for a single message with structured output
     * (class-driven) and a caller-supplied {@link RuntimeContext}. Mirrors
     * {@code ReActAgent#streamEvents(Msg, Class, RuntimeContext)} with the same
     * sandbox-lifecycle acquire/release semantics.
     *
     * @param msg input message
     * @param structuredModel class defining the expected structure
     * @param ctx runtime context to propagate into the call
     * @return event stream covering the full agent invocation lifecycle
     */
    public Flux<AgentEvent> streamEvents(Msg msg, Class<?> structuredModel, RuntimeContext ctx) {
        return streamEvents(List.of(msg), structuredModel, ctx);
    }

    /**
     * Stream fine-grained {@link AgentEvent}s for a single message with structured output
     * (JSON-schema-driven) and a caller-supplied {@link RuntimeContext}. Mirrors
     * {@code ReActAgent#streamEvents(Msg, JsonNode, RuntimeContext)} with the same
     * sandbox-lifecycle acquire/release semantics.
     *
     * @param msg input message
     * @param schema JSON schema defining the expected structure
     * @param ctx runtime context to propagate into the call
     * @return event stream covering the full agent invocation lifecycle
     */
    public Flux<AgentEvent> streamEvents(Msg msg, JsonNode schema, RuntimeContext ctx) {
        return streamEvents(List.of(msg), schema, ctx);
    }

    /**
     * @deprecated Use {@link #streamEvents(String, RuntimeContext)} with explicit runtime context.
     */
    @Deprecated(since = "2.2.0")
    public Flux<AgentEvent> streamEvents(String text) {
        return streamEvents(new UserMessage(text), RuntimeContext.empty());
    }

    /**
     * Stream fine-grained {@link AgentEvent}s for a plain text input with a caller-supplied
     * {@link RuntimeContext}.
     *
     * @param text input text (wrapped into a {@link UserMessage})
     * @param ctx  runtime context to propagate into the call
     * @return event stream covering the full agent invocation lifecycle
     */
    public Flux<AgentEvent> streamEvents(String text, RuntimeContext ctx) {
        return streamEvents(new UserMessage(text), ctx);
    }

    /**
     * Stream fine-grained {@link AgentEvent}s for a plain text input with structured output
     * (class-driven) and a caller-supplied {@link RuntimeContext}. Mirrors
     * {@code ReActAgent#streamEvents(String, Class, RuntimeContext)} with the same
     * sandbox-lifecycle acquire/release semantics.
     *
     * @param text input text (wrapped into a {@link UserMessage})
     * @param structuredModel class defining the expected structure
     * @param ctx runtime context to propagate into the call
     * @return event stream covering the full agent invocation lifecycle
     */
    public Flux<AgentEvent> streamEvents(
            String text, Class<?> structuredModel, RuntimeContext ctx) {
        return streamEvents(new UserMessage(text), structuredModel, ctx);
    }

    /**
     * Stream fine-grained {@link AgentEvent}s for a plain text input with structured output
     * (JSON-schema-driven) and a caller-supplied {@link RuntimeContext}. Mirrors
     * {@code ReActAgent#streamEvents(String, JsonNode, RuntimeContext)} with the same
     * sandbox-lifecycle acquire/release semantics.
     *
     * @param text input text (wrapped into a {@link UserMessage})
     * @param schema JSON schema defining the expected structure
     * @param ctx runtime context to propagate into the call
     * @return event stream covering the full agent invocation lifecycle
     */
    public Flux<AgentEvent> streamEvents(String text, JsonNode schema, RuntimeContext ctx) {
        return streamEvents(new UserMessage(text), schema, ctx);
    }

    /**
     * Stream fine-grained {@link AgentEvent}s for a list of messages with a caller-supplied
     * {@link RuntimeContext}. The harness wraps the delegate's
     * {@code ReActAgent#streamEvents(List, RuntimeContext)} with the same sandbox-lifecycle
     * acquire/release semantics that the {@code call(...)} family uses, so streaming and
     * blocking callers behave consistently with respect to sandbox warm-up.
     *
     * <p>Synchronous subagent events spawned via {@code agent_spawn} / {@code agent_send} are
     * forwarded into this stream in real time with a {@link AgentEvent#getSource() source} tag
     * identifying the originating child agent.
     *
     * @param msgs input messages
     * @param ctx runtime context to propagate into the call
     * @return event stream covering the full agent invocation lifecycle
     */
    public Flux<AgentEvent> streamEvents(List<Msg> msgs, RuntimeContext ctx) {
        RuntimeContext effective =
                ensureSessionDefaults(ctx != null ? ctx : RuntimeContext.empty());
        return wrappedStreamEvents(effective, eff -> delegate.streamEvents(msgs, eff));
    }

    /**
     * Stream fine-grained {@link AgentEvent}s with structured output (class-driven) and a
     * caller-supplied {@link RuntimeContext}. Mirrors {@code ReActAgent#streamEvents(List, Class,
     * RuntimeContext)} with the same sandbox-lifecycle acquire/release semantics.
     *
     * @param msgs input messages
     * @param structuredModel class defining the expected structure
     * @param ctx runtime context to propagate into the call
     * @return event stream covering the full agent invocation lifecycle
     */
    public Flux<AgentEvent> streamEvents(
            List<Msg> msgs, Class<?> structuredModel, RuntimeContext ctx) {
        RuntimeContext effective =
                ensureSessionDefaults(ctx != null ? ctx : RuntimeContext.empty());
        return wrappedStreamEvents(
                effective, eff -> delegate.streamEvents(msgs, structuredModel, eff));
    }

    /**
     * Stream fine-grained {@link AgentEvent}s with structured output (JSON-schema-driven) and a
     * caller-supplied {@link RuntimeContext}. Mirrors {@code ReActAgent#streamEvents(List, JsonNode,
     * RuntimeContext)} with the same sandbox-lifecycle acquire/release semantics.
     *
     * @param msgs input messages
     * @param schema JSON schema defining the expected structure
     * @param ctx runtime context to propagate into the call
     * @return event stream covering the full agent invocation lifecycle
     */
    public Flux<AgentEvent> streamEvents(List<Msg> msgs, JsonNode schema, RuntimeContext ctx) {
        RuntimeContext effective =
                ensureSessionDefaults(ctx != null ? ctx : RuntimeContext.empty());
        return wrappedStreamEvents(effective, eff -> delegate.streamEvents(msgs, schema, eff));
    }

    @Override
    public Mono<Void> observe(Msg msg) {
        return delegate.observe(msg);
    }

    @Override
    public Mono<Void> observe(List<Msg> msgs) {
        return delegate.observe(msgs);
    }

    public Toolkit getToolkit() {
        return delegate.getToolkit();
    }

    // ==================== Call/stream wrappers ====================

    // Keep releases on boundedElastic. A parked guard can yield its worker to
    // an independent session without creating a thread for every queued call.
    private static final ForkJoinPool SANDBOX_ACQUIRE_POOL =
            sandboxAcquirePool(Schedulers.DEFAULT_BOUNDED_ELASTIC_SIZE);

    static ForkJoinPool sandboxAcquirePool(int parallelism) {
        return new ForkJoinPool(
                parallelism,
                pool -> {
                    var worker = ForkJoinPool.defaultForkJoinWorkerThreadFactory.newThread(pool);
                    worker.setName("as-sandbox-acquire-" + worker.getPoolIndex());
                    return worker;
                },
                null,
                true,
                parallelism,
                parallelism + InProcessSandboxExecutionGuard.MAX_WAITERS_PER_KEY,
                1,
                null,
                60,
                TimeUnit.SECONDS);
    }

    /**
     * Acquires the sandbox for {@code effective} on {@link #SANDBOX_ACQUIRE_POOL}, returning
     * the same context as the reactive resource. The guard's {@code semaphore.acquire()} can block
     * for the entire duration of a same-slot peer call (issue #2800), so it must never run on the
     * subscriber's thread — a shared event loop there would stall unrelated sessions. Used as the
     * resource supplier for the {@code usingWhen} wrappers below.
     *
     * <p>Cancellation safety: {@code usingWhen} only registers its cleanup once the resource is
     * emitted. If the subscription is cancelled after {@code acquireForCall} already took the
     * permit and started the container but before the value reaches {@code usingWhen}, that value
     * is dropped unconsumed and cleanup never runs — leaking the permit and container forever
     * (issue #2800). {@link #acquireOffThread} closes that window by releasing whenever a cancel
     * and a finished acquire coincide. The compensating release is scheduled on {@code
     * boundedElastic}, just like normal cleanup, so cancellation never blocks the caller's thread;
     * {@code releaseForCall} is idempotent (it no-ops once the per-call binding is invalidated), so
     * it stays safe even though the normal path releases via {@code usingWhen}.
     */
    private Mono<RuntimeContext> acquireSandboxOffThread(RuntimeContext effective) {
        return Mono.defer(
                () -> {
                    RuntimeContext ctx = prepareCapabilitySurface(effective);
                    if (sandboxLifecycleMw == null) {
                        return Mono.just(ctx);
                    }
                    return acquireOffThread(
                            ctx,
                            () -> sandboxLifecycleMw.acquireForCall(ctx),
                            sandboxLifecycleMw::releaseForCall);
                });
    }

    /**
     * Runs the (potentially blocking) {@code acquire} on {@link #SANDBOX_ACQUIRE_POOL} and
     * yields {@code ctx} as the reactive resource. Package-private so a test can inject an arbitrary
     * blocking action and assert it never runs on the subscriber's thread.
     */
    static Mono<RuntimeContext> acquireOffThread(RuntimeContext ctx, Runnable acquire) {
        return acquireOffThread(ctx, acquire, orphaned -> {});
    }

    /**
     * Like {@link #acquireOffThread(RuntimeContext, Runnable)}, but invokes {@code
     * releaseOnCancel} exactly once if the subscription is cancelled after {@code acquire} has
     * completed — the window where {@code usingWhen} would otherwise never see the resource and so
     * never clean it up (issue #2800). Package-private so a test can assert the compensation fires
     * on cancel-during-acquire.
     *
     * <p>ForkJoinTask cancellation does not interrupt a parked worker. Wrap the
     * acquire in a FutureTask to interrupt the wait. If a client ignores that
     * interrupt, the second of completion and cancellation releases the binding.
     */
    static Mono<RuntimeContext> acquireOffThread(
            RuntimeContext ctx, Runnable acquire, Consumer<RuntimeContext> releaseOnCancel) {
        return Mono.create(
                sink -> {
                    AtomicBoolean completedOrCancelled = new AtomicBoolean();
                    Runnable compensate =
                            () ->
                                    releaseOffThread(() -> releaseOnCancel.accept(ctx))
                                            .subscribe(
                                                    ignored -> {},
                                                    error ->
                                                            log.warn(
                                                                    "[harness] Failed to release"
                                                                        + " sandbox after cancelled"
                                                                        + " acquire",
                                                                    error));
                    var task =
                            new FutureTask<Void>(
                                    () -> {
                                        try {
                                            acquire.run();
                                        } catch (Throwable error) {
                                            sink.error(error);
                                            return;
                                        }
                                        if (completedOrCancelled.getAndSet(true)) {
                                            compensate.run();
                                        } else {
                                            sink.success(ctx);
                                        }
                                    },
                                    null);
                    sink.onCancel(
                            () -> {
                                task.cancel(true);
                                if (completedOrCancelled.getAndSet(true)) {
                                    compensate.run();
                                }
                            });
                    SANDBOX_ACQUIRE_POOL.execute(task);
                });
    }

    /**
     * Releases the sandbox on a boundedElastic thread. Persist + container stop + {@code
     * lease.close()} are all blocking, so like {@link #acquireSandboxOffThread} they must stay off
     * the subscriber's thread. Runs on {@code boundedElastic} rather than {@link
     * #SANDBOX_ACQUIRE_POOL} so it can never be starved by the acquire waiters it must wake.
     * {@code usingWhen} invokes this on complete, error and cancel alike, so the guard lease is
     * always released.
     */
    private Mono<Void> releaseSandboxOffThread(RuntimeContext eff) {
        return sandboxLifecycleMw == null
                ? Mono.empty()
                : releaseOffThread(() -> sandboxLifecycleMw.releaseForCall(eff));
    }

    /**
     * Runs the (potentially blocking) {@code release} on a boundedElastic thread. Package-private so
     * a test can assert the release never runs on the subscriber's thread either.
     */
    static Mono<Void> releaseOffThread(Runnable release) {
        return Mono.<Void>fromRunnable(release).subscribeOn(Schedulers.boundedElastic());
    }

    private Mono<Msg> wrappedCall(
            RuntimeContext effective, Function<RuntimeContext, Mono<Msg>> inner) {
        return Mono.usingWhen(
                        acquireSandboxOffThread(effective), inner, this::releaseSandboxOffThread)
                .contextWrite(InboxMiddleware::retainSubagentTaskHints);
    }

    /**
     * @deprecated since 2.0.0, for removal alongside the {@link #stream(List, StreamOptions)}
     *     family. Replaced by {@link #wrappedStreamEvents(RuntimeContext, Function)}.
     */
    @Deprecated(since = "2.0.0", forRemoval = true)
    private Flux<Event> wrappedStream(
            RuntimeContext effective, Function<RuntimeContext, Flux<Event>> inner) {
        return Flux.usingWhen(
                        acquireSandboxOffThread(effective), inner, this::releaseSandboxOffThread)
                .contextWrite(InboxMiddleware::retainSubagentTaskHints);
    }

    private Flux<AgentEvent> wrappedStreamEvents(
            RuntimeContext effective, Function<RuntimeContext, Flux<AgentEvent>> inner) {
        return Flux.usingWhen(
                        acquireSandboxOffThread(effective), inner, this::releaseSandboxOffThread)
                .contextWrite(InboxMiddleware::retainSubagentTaskHints);
    }

    /**
     * Resolves the capability surface for this call, mirroring the core funnel rules: with no
     * resolver any inherited surface is kept as-is (sub-agents reuse the parent's without
     * re-resolving); a configured resolver resolves fresh per call, and when the rc already
     * carries a surface (this harness running as a sub-agent) the result goes into a derived
     * copy so the parent chain is never written in place.
     *
     * <p>Runs in the sandbox-acquire resource phase deliberately BEFORE {@code acquireForCall}:
     * the pre-start callback stages marketplace skill files into {@code .skills-cache} for
     * sandbox projection, so the grant set must already be on the rc — otherwise ungranted
     * skill files would be materialised and readable from the sandbox shell. The inner delegate
     * is built without a resolver and therefore keeps this surface by reference.
     */
    private RuntimeContext prepareCapabilitySurface(RuntimeContext effective) {
        if (capabilityResolver == null) {
            return effective;
        }
        CapabilitySurface resolved;
        try {
            resolved = capabilityResolver.resolve(effective, this);
        } catch (RuntimeException e) {
            // Same policy as the core funnel: broken authorization infrastructure is not
            // "no grants" — abort the call instead of silently trimming nothing.
            log.error(
                    "CapabilityResolver failed; aborting the call (userId={}, agentId={})",
                    effective.getUserId(),
                    getName(),
                    e);
            throw e;
        }
        CapabilitySurface surface = resolved != null ? resolved : CapabilitySurface.ALLOW_ALL;
        CapabilitySurface present = effective.get(CapabilitySurface.class);
        if (present == surface) {
            return effective;
        }
        RuntimeContext target =
                present == null ? effective : RuntimeContext.builder().from(effective).build();
        target.put(CapabilitySurface.class, surface);
        return target;
    }

    /**
     * Fills in a default {@code sessionId} when the caller didn't provide one, and injects the
     * default sandbox context. The agent's persistence backend is bound at builder time via
     * {@code .stateStore(...)}; the per-call routing is via {@code (userId, sessionId)} on the
     * RuntimeContext (consumed by {@code ReActAgent.activateSlotForContext}).
     */
    private RuntimeContext ensureSessionDefaults(RuntimeContext ctx) {
        RuntimeContext source = ctx != null ? ctx : RuntimeContext.empty();
        boolean hostedChild = source.get(SubagentExecution.class) != null;
        String ctxSessionId = source.getSessionId();
        if (ctxSessionId == null || ctxSessionId.isBlank()) {
            ctxSessionId = getName();
        }
        AbstractFilesystem sourceFs = source.get(AbstractFilesystem.class);
        SandboxContext sandboxCtx =
                source.get(SandboxContext.class) != null
                        ? source.get(SandboxContext.class)
                        : defaultSandboxContext;
        AbstractFilesystem fs = workspaceManager != null ? workspaceManager.getFilesystem() : null;

        if (ctxSessionId.equals(source.getSessionId())
                && sandboxCtx == source.get(SandboxContext.class)
                && (fs == null || sourceFs != null)
                && (!hostedChild
                        || Boolean.TRUE.equals(source.get(ToolCallParam.CALL_CONTEXT_KEY)))) {
            return source;
        }
        RuntimeContext.Builder b = RuntimeContext.builder(source).sessionId(ctxSessionId);
        if (hostedChild) b.put(ToolCallParam.CALL_CONTEXT_KEY, true);
        b.put(SandboxContext.class, sandboxCtx);
        if (sourceFs == null && fs != null) {
            b.put(AbstractFilesystem.class, fs);
        }
        if (workspaceManager != null) {
            b.put(WorkspaceManager.class, workspaceManager);
        }
        if (pathNormalizer != null) {
            b.put(WorkspacePathNormalizer.class, pathNormalizer);
        }
        return b.build();
    }

    /** Describes a versioned Harness without constructing an Agent or opening a workspace. */
    public static Definition definition(String name, String version, Supplier<Builder> factory) {
        return new Definition(name, version, factory, List.of());
    }

    /** Immutable deployment definition. Each invocation receives a fresh builder from the factory. */
    public record Definition(
            String name, String version, Supplier<Builder> factory, List<AsyncSubagent> subagents) {
        public Definition {
            if (name == null || name.isBlank() || version == null || version.isBlank())
                throw new IllegalArgumentException("A Harness definition needs a name and version");
            Objects.requireNonNull(factory, "factory");
            subagents = List.copyOf(subagents);
            if (subagents.stream().map(AsyncSubagent::name).distinct().count() != subagents.size())
                throw new IllegalArgumentException("Duplicate async subagent name in " + name);
        }

        public Definition subagents(List<AsyncSubagent> children) {
            return new Definition(name, version, factory, children);
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * Default state directory for the built-in {@link JsonFileAgentStateStore} backend:
     * {@code ~/.agentscope/state/<agentId>/}. Lives outside any workspace so agent state
     * (a prerequisite for restoring the workspace via {@link
     * io.agentscope.harness.agent.sandbox.SandboxState#getWorkspaceSpec()}) is not entangled
     * with workspace data.
     *
     * <p>The base directory ({@code ~/.agentscope/state}) can be overridden via the
     * {@code agentscope.state.home} system property. This is primarily for tests / CI to
     * redirect state into a build-scoped temporary directory rather than polluting the
     * developer's real home directory; production deployments generally don't need it.
     */
    static Path defaultStateDir(String agentId) {
        String override = System.getProperty("agentscope.state.home");
        Path root =
                override != null && !override.isBlank()
                        ? Paths.get(override)
                        : Paths.get(System.getProperty("user.home"), ".agentscope", "state");
        return root.resolve(agentId);
    }

    /** System property that overrides the default workspace directory. */
    static final String WORKSPACE_PROPERTY = "agentscope.workspace";

    /** Environment variable that overrides the default workspace directory. */
    static final String WORKSPACE_ENV = "AGENTSCOPE_WORKSPACE";

    /**
     * Resolves the workspace directory to use when {@link Builder#workspace(Path)} /
     * {@link Builder#workspace(String)} was not set explicitly.
     *
     * <p>Resolution order (highest priority first):
     * <ol>
     *   <li>{@code agentscope.workspace} system property</li>
     *   <li>{@code AGENTSCOPE_WORKSPACE} environment variable</li>
     *   <li>{@code ${user.dir}/.agentscope/workspace} (built-in default)</li>
     * </ol>
     *
     * <p>The system property / environment variable are primarily useful for container image
     * deployments, where the workspace location is injected at run time rather than hard-coded
     * in application code.
     *
     * @return the resolved default workspace directory; never {@code null}
     */
    static Path resolveDefaultWorkspace() {
        String property = System.getProperty(WORKSPACE_PROPERTY);
        if (property != null && !property.isBlank()) {
            return Paths.get(property.strip());
        }
        String env = System.getenv(WORKSPACE_ENV);
        if (env != null && !env.isBlank()) {
            return Paths.get(env.strip());
        }
        return Paths.get(System.getProperty("user.dir")).resolve(".agentscope/workspace");
    }

    /**
     * Returns true when the given session is a local in-process implementation that cannot share
     * state across nodes. Used by sandbox / remote-filesystem fail-fast checks to reject
     * configurations that would silently leak per-node state in distributed deployments.
     */
    static boolean isLocalSession(AgentStateStore stateStore) {
        return stateStore instanceof JsonFileAgentStateStore
                || stateStore instanceof InMemoryAgentStateStore;
    }

    // ==================== Builder ====================

    /**
     * Builder for {@link HarnessAgent}. Owns the harness orchestration: workspace + filesystem +
     * sandbox + hooks/middlewares + tools + skills + subagents + tools.json + plan-mode.
     */
    public static class Builder {
        private ThreadJournalStore threadJournalStore;
        private SandboxJournalBinding inheritedSandboxJournal;
        private boolean journalEnabled = true;

        private record SandboxJournalBinding(
                BaseStore store, String parentAgentId, IsolationScope isolationScope) {}

        Consumer<Builder> journalConfigurer() {
            boolean enabled = journalEnabled;
            var store = threadJournalStore;
            var sandboxJournal =
                    enabled
                                    && store == null
                                    && sandboxFilesystemSpec != null
                                    && distributedStore != null
                            ? new SandboxJournalBinding(
                                    distributedStore.baseStore(),
                                    resolveAgentId(),
                                    sandboxFilesystemSpec.getIsolationScope() != null
                                            ? sandboxFilesystemSpec.getIsolationScope()
                                            : IsolationScope.USER)
                            : null;
            return child -> {
                child.journalEnabled(enabled);
                if (store != null) child.threadJournalStore(store);
                // An isolated child builds its own sandbox and does not inherit DistributedStore.
                child.inheritedSandboxJournal = sandboxJournal;
            };
        }

        /** Use native Thread journals, or state-store snapshots when disabled. */
        public Builder journalEnabled(boolean enabled) {
            this.journalEnabled = enabled;
            inner.journalEnabled(enabled);
            return this;
        }

        /** Override native history storage while preserving runtime commit semantics. */
        public Builder threadJournalStore(ThreadJournalStore store) {
            this.threadJournalStore = Objects.requireNonNull(store);
            return this;
        }

        private final ReActAgent.Builder inner = ReActAgent.builder();

        // ---- Mirrored fields readable by HarnessAgentBuilderSupport ----
        // These mirror the values forwarded to `inner` so the helpers + subagent factories
        // can read them without crossing package-private boundaries on ReActAgent.Builder.

        String name;
        String description;
        String sysPrompt;
        boolean checkRunning = true;
        boolean enablePendingToolRecovery = false;
        Model model;
        Toolkit toolkit = newDefaultToolkit();
        private boolean enableMetaTool;
        int maxIters = 10;
        ExecutionConfig modelExecutionConfig;
        ExecutionConfig toolExecutionConfig;
        GenerateOptions generateOptions;
        final Set<Hook> hooks = new LinkedHashSet<>();
        final List<MiddlewareBase> middlewares = new ArrayList<>();

        // ---- Harness orchestration fields ----

        String agentId;
        final List<AgentSkillRepository> skillRepositories = new ArrayList<>();
        Path projectGlobalSkillsDir;

        Path workspace;
        String environmentMemory;
        AbstractFilesystem abstractFilesystem;
        boolean leafSubagent = false;
        boolean agentTracingLogEnabled = true;
        CompactionConfig compactionConfig = CompactionConfig.builder().build();
        MemoryConfig memoryConfig = MemoryConfig.defaults();
        ToolResultEvictionConfig toolResultEvictionConfig = ToolResultEvictionConfig.defaults();
        boolean disableCompaction = false;
        ContextPolicy contextPolicy = ContextPolicy.defaults();
        ContextSources contextSources = ContextSources.empty();
        ContextSelectionPolicy contextSelectionPolicy = ContextSelectionPolicy.defaults();

        /** Loads read-only business data before each reasoning request, not during registration. */
        public Builder contextSource(String id, ContextSource source) {
            contextSources = contextSources.withSource(id, source, ContextSourceOptions.defaults());
            return this;
        }

        /** Source failures and budget eviction are independent policies. */
        public Builder contextSource(
                String id, ContextSource source, Consumer<ContextSourceOptions.Builder> configure) {
            var options = ContextSourceOptions.builder();
            Objects.requireNonNull(configure).accept(options);
            contextSources = contextSources.withSource(id, source, options.build());
            return this;
        }

        /** Adds a named stable instruction from trusted application configuration. */
        public Builder instruction(String id, String content) {
            contextSources = contextSources.withInstruction(id, content);
            return this;
        }

        /** Selects task projections and the optional candidate tool; does not run verification. */
        public Builder taskContext(TaskContextOptions options) {
            contextSources = contextSources.withTaskContext(options);
            return this;
        }

        public Builder contextSelectionPolicy(ContextSelectionPolicy policy) {
            contextSelectionPolicy = Objects.requireNonNull(policy);
            return this;
        }

        /** Configures final model input budgeting and metadata-only context observations. */
        public Builder contextPolicy(ContextPolicy policy) {
            this.contextPolicy = Objects.requireNonNull(policy);
            return this;
        }

        boolean disableToolResultEviction = false;
        boolean disableRepeatedFailureGuard = false;

        final List<SubagentDeclaration> subagentDeclarations = new ArrayList<>();
        final List<HarnessAgentBuilderSupport.SubagentFactoryEntry> customSubagentFactories =
                new ArrayList<>();
        TaskRepository taskRepository;
        Object externalSubagentTool;
        Function<String, Model> modelResolver;
        CapabilityResolver capabilityResolver;
        final List<String> additionalContextFiles = new ArrayList<>();
        int maxContextTokens = 8000;

        ArtifactDeliveryTarget artifactDeliveryTarget;
        boolean disableFilesystemTools = false;
        int readFileMaxChars = FilesystemTool.DEFAULT_MAX_READ_CHARS;
        boolean disableShellTool = false;
        boolean disableWebTools = false;

        /** Optional caller-supplied client used by the built-in web tools; {@code null} = default. */
        HttpClient webHttpClient;

        /**
         * Harness-owned long-term memory is opt-in: no memory tools, flush/consolidation, or
         * {@code MEMORY.md} injection unless the application enables it.
         */
        boolean enableLongTermMemory = false;

        /** Explicit {@code memory(MemoryConfig)} also opts in; see {@code memory()}. */
        boolean memoryConfigured = false;

        boolean disableMemoryTools = false;
        boolean disableMemoryHooks = false;
        boolean disableWorkspaceContext = false;
        boolean disableAtPathExpansion = false;
        boolean disableSubagents = false;
        boolean disableDynamicSkills = false;
        boolean disableDefaultWorkspaceSkills = false;
        boolean disableDynamicSubagents = false;
        boolean disableToolsConfig = false;

        boolean skillManageToolEnabled = false;
        SkillManageConfig skillManageConfig;
        SkillPromotionGate promotionGate;
        SkillVisibilityFilter visibilityFilter;
        String environment = "prod";
        boolean skillCuratorEnabled = false;
        SkillCuratorConfig skillCuratorConfig;
        io.agentscope.core.skill.SkillFilter skillFilter;
        PermissionContextState permissionContextOverride;

        boolean planModeEnabled = false;
        boolean planModeAllowShell = false;
        String planFileDir = PlanModeManager.DEFAULT_PLAN_DIR;

        ToolsConfig toolsConfigOverride;
        McpServerRegistrationListener mcpServerRegistrationListener;

        SandboxFilesystemSpec sandboxFilesystemSpec;
        RemoteFilesystemSpec remoteFilesystemSpec;
        LocalFilesystemSpec localFilesystemSpec;
        final Map<String, AbstractFilesystem> filesystemRoutes = new LinkedHashMap<>();

        // Legacy state persistence and sandbox infrastructure slots. Native conversation
        // recovery always uses ThreadJournalStore, independently of this optional backend.
        AgentStateStore stateStoreOverride;

        DistributedStore distributedStore;

        io.agentscope.harness.agent.bus.MessageBus messageBus;
        java.time.Duration asyncToolTimeout;
        boolean executionHostHandlesAsyncWork;
        io.agentscope.harness.agent.bus.AsyncToolRegistry asyncToolRegistry;

        io.agentscope.harness.agent.team.TeamClient teamsModeClient;
        io.agentscope.harness.agent.team.TeamContext teamsModeContext;
        String teamsModeSessionId;

        private Builder() {}

        /**
         * Enables AgentTeams mode: attaches {@link
         * io.agentscope.harness.agent.middleware.TeamsMiddleware} and registers the role-clipped
         * {@code team} tool for the supplied team context.
         */
        public Builder teamsMode(
                io.agentscope.harness.agent.team.TeamClient teamClient,
                io.agentscope.harness.agent.team.TeamContext teamContext) {
            return teamsMode(teamClient, teamContext, null);
        }

        /**
         * Same as {@link #teamsMode(io.agentscope.harness.agent.team.TeamClient,
         * io.agentscope.harness.agent.team.TeamContext)} but also binds the middleware to {@code
         * sessionId} so team wakeups addressed at that session reach this agent.
         */
        public Builder teamsMode(
                io.agentscope.harness.agent.team.TeamClient teamClient,
                io.agentscope.harness.agent.team.TeamContext teamContext,
                String sessionId) {
            this.teamsModeClient = teamClient;
            this.teamsModeContext = teamContext;
            this.teamsModeSessionId = sessionId;
            return this;
        }

        /**
         * Returns a new {@link Builder} pre-populated with as much of the given {@link ReActAgent}'s
         * observable configuration as can be read back from public getters.
         *
         * <p>This is a <b>partial</b> migration helper. The caller still needs to set every
         * harness-specific concern explicitly (workspace, filesystem, sandbox, subagents, skills,
         * plan mode, etc.) — those have no analog on a vanilla {@link ReActAgent}, so they cannot
         * be derived from {@code agent}.
         *
         * <h4>What this method copies</h4>
         *
         * <table border="1">
         *   <caption>Fields copied from the source ReActAgent</caption>
         *   <tr><th>Group</th><th>Field</th><th>Source</th></tr>
         *   <tr><td rowspan="7">Observable configuration</td>
         *       <td>{@code name}</td><td>{@code agent.getName()}</td></tr>
         *   <tr><td>{@code description}</td><td>{@code agent.getDescription()}</td></tr>
         *   <tr><td>{@code sysPrompt}</td><td>{@code agent.getSysPrompt()}</td></tr>
         *   <tr><td>{@code model}</td><td>{@code agent.getModel(null)} — an identity-mode source
         *       is pinned to its identity's current instance (harness orchestration needs a
         *       {@code Model} at build time, not a lazy per-run reference)</td></tr>
         *   <tr><td>{@code maxIters}</td><td>{@code agent.getMaxIters()}</td></tr>
         *   <tr><td>{@code generateOptions}</td><td>{@code agent.getGenerateOptions()}</td></tr>
         *   <tr><td>{@code toolkit}</td><td>defensive copy via {@code agent.getToolkit().copy()}</td></tr>
         *   <tr><td rowspan="3">Persistence</td>
         *       <td>{@code session}</td><td>{@code agent.getStateStore()} if non-null</td></tr>
         *   <tr><td>{@code conflictPolicy}</td><td>{@code agent.getConflictPolicy()}</td></tr>
         *   <tr><td>{@code defaultSessionId}</td><td>{@code agent.getDefaultSessionId()} if non-null</td></tr>
         *   <tr><td rowspan="3">Model resilience (from {@code agent.getModelConfig()})</td>
         *       <td>{@code maxRetries}</td><td>{@link ModelConfig#maxRetries()}</td></tr>
         *   <tr><td>{@code fallbackModel}</td><td>{@link ModelConfig#fallbackModel()} if non-null</td></tr>
         *   <tr><td>{@code failoverListener}</td><td>{@link ModelConfig#failoverListener()} if non-null</td></tr>
         *   <tr><td>Reasoning loop (from {@code agent.getReactConfig()})</td>
         *       <td>{@code stopOnReject}</td><td>{@link ReactConfig#stopOnReject()}</td></tr>
         *   <tr><td rowspan="2">Execution</td>
         *       <td>{@code modelExecutionConfig}</td><td>{@code agent.getModelExecutionConfig()} if non-null</td></tr>
         *   <tr><td>{@code toolExecutionConfig}</td><td>{@code agent.getToolExecutionConfig()} if non-null</td></tr>
         *   <tr><td rowspan="4">Behavior</td>
         *       <td>{@code toolExecutionContext}</td><td>{@code agent.getToolExecutionContext()} if non-null</td></tr>
         *   <tr><td>{@code enablePendingToolRecovery}</td><td>{@code agent.isPendingToolRecoveryEnabled()}</td></tr>
         *   <tr><td>{@code maxIncompleteTaskContinuations}</td><td>{@code agent.getMaxIncompleteTaskContinuations()}</td></tr>
         *   <tr><td>{@code checkRunning}</td><td>{@code agent.isCheckRunning()}</td></tr>
         *   <tr><td>Permissions</td>
         *       <td>{@code permissionContext}</td><td>{@code agent.getPermissionContext()} if non-null
         *           (the same {@link PermissionContextState} is reused; it carries the rules registered
         *           on the source engine)</td></tr>
         *   <tr><td>Extension surface</td>
         *       <td>{@code middlewares}</td><td>{@code agent.getMiddlewares()} copied, excluding
         *           harness runtime middlewares</td></tr>
         *   <tr><td>Legacy extension</td>
         *       <td>{@code hooks}</td><td>{@code agent.getHooks()} appended as-is ({@link Hook}
         *           itself is {@code @Deprecated(forRemoval=true)}; prefer middlewares for new
         *           code)</td></tr>
         * </table>
         *
         * <p>The toolkit copy rebinds its meta tool. Harness task tools are rebuilt with their
         * task-list configuration; user tools and explicit replacements are retained.
         *
         * <h4>What this method does <b>not</b> copy</h4>
         *
         * <p><b>Skipped — harness-only, has no source on a {@code ReActAgent}.</b> These
         * <i>must</i> be configured on the returned builder if you want HarnessAgent semantics:
         * <ul>
         *   <li>Workspace &amp; filesystem: {@link #workspace(Path)}, {@link #filesystem(SandboxFilesystemSpec)},
         *       {@link #filesystem(LocalFilesystemSpec)}, {@link #filesystem(RemoteFilesystemSpec)},
         *       {@link #abstractFilesystem(AbstractFilesystem)},
         *       {@link #environmentMemory(String)}, {@link #readFileMaxChars(int)}</li>
         *   <li>Subagents: {@link #subagent(SubagentDeclaration)}, {@link #subagents(List)},
         *       {@link #subagentFactory(String, Function)},
         *       {@link #subagentFactory(SubagentDeclaration, SubagentFactory)},
         *       {@link #externalSubagentTool(Object)},
         *       {@link #taskRepository(TaskRepository)}, {@link #modelResolver(Function)}</li>
         *   <li>Skill governance: {@link #skillRepository(AgentSkillRepository)},
         *       {@link #projectGlobalSkillsDir(Path)},
         *       {@link #enableSkillManageTool(SkillManageConfig)},
         *       {@link #enableSkillCurator(SkillCuratorConfig)},
         *       {@link #enableSkillPromotionGate(SkillPromotionGate, SkillVisibilityFilter)},
         *       {@link #skillFilter(io.agentscope.core.skill.SkillFilter)},
         *       {@link #environment(String)}</li>
         *   <li>Plan mode: {@link #enablePlanMode()}, {@link #planFileDirectory(String)}</li>
         *   <li>Context engineering: {@link #additionalContextFile(String)},
         *       {@link #maxContextTokens(int)}, {@link #compaction(CompactionConfig)},
         *       {@link #toolResultEviction(ToolResultEvictionConfig)},
         *       {@link #toolsConfig(ToolsConfig)},
         *       {@link #mcpServerRegistrationListener(McpServerRegistrationListener)}</li>
         *   <li>All {@code disableXxx()} toggles and {@link #enableAgentTracingLog(boolean)}</li>
         * </ul>
         *
         * <h4>Behavior caveats</h4>
         *
         * <p>Even after this method, the built {@code HarnessAgent} is <b>not</b> behaviorally
         * equivalent to the source {@code ReActAgent}: HarnessAgent installs additional
         * orchestration (workspace projection, agent-tracing middleware, default skill /
         * subagent middlewares) that the source did not have. Native session history defaults
         * to the workspace backend; explicit legacy mode uses a JsonFileAgentStateStore under
         * {@code ~/.agentscope/state/<agentId>/}. Existing snapshots require explicit migration.
         *
         * @param agent source {@link ReActAgent} to inherit observable configuration from
         * @return a new {@link Builder} pre-populated with the inheritable subset
         */
        public static Builder fromAgent(ReActAgent agent) {
            Builder b = new Builder();
            if (agent.getModelRequestPreparer() instanceof HarnessContextBuilder contextBuilder) {
                b.contextPolicy(contextBuilder.policy());
                b.contextSources = contextBuilder.sources();
                b.contextSelectionPolicy(contextBuilder.selectionPolicy());
            }

            // Observable configuration.
            b.name(agent.getName());
            b.description(agent.getDescription());
            b.sysPrompt(agent.getSysPrompt());
            // Identity-mode sources are pinned to the identity's current instance: harness
            // orchestration needs a Model at build time, not a lazy per-run reference.
            b.model(agent.getModel(null));
            b.maxIters(agent.getMaxIters());
            b.generateOptions(agent.getGenerateOptions());
            List<AgentTool> frameworkTools =
                    new ArrayList<>(
                            agent.getMiddlewares().stream()
                                    .filter(HarnessToolBindings.class::isInstance)
                                    .map(HarnessToolBindings.class::cast)
                                    .flatMap(bindings -> bindings.tools().values().stream())
                                    .toList());
            if (b.contextSources.taskContext().requirementProposals()) {
                // Plain ReActAgent sources have no Harness ownership marker.
                frameworkTools.addAll(
                        agent.getToolkit().getToolsFromSource(RequirementTools.class));
            }
            b.toolkit(agent.getToolkit().copyExcludingTools(frameworkTools));
            // Long-term memory is opt-in; preserve it only when the source actually exposed it
            // (the toolkit is the observable signal, the builder flag is not).
            b.enableLongTermMemory = agent.getToolkit().getTool("memory_search") != null;
            // Persistence.
            AgentStateStore srcSession = agent.getStateStore();
            if (srcSession != null) {
                b.stateStore(srcSession);
            }
            b.conflictPolicy(agent.getConflictPolicy());
            String srcDefaultSessionId = agent.getDefaultSessionId();
            if (srcDefaultSessionId != null) {
                b.defaultSessionId(srcDefaultSessionId);
            }

            // Model resilience.
            ModelConfig mc = agent.getModelConfig();
            if (mc != null) {
                b.maxRetries(mc.maxRetries());
                if (mc.fallbackModel() != null) {
                    b.fallbackModel(mc.fallbackModel());
                }
                if (mc.failoverListener() != null) {
                    b.failoverListener(mc.failoverListener());
                }
            }

            // Reasoning loop. maxIters already covered above; only stopOnReject left.
            ReactConfig rc = agent.getReactConfig();
            if (rc != null) {
                b.stopOnReject(rc.stopOnReject());
            }

            // Execution configs.
            ExecutionConfig srcModelExec = agent.getModelExecutionConfig();
            if (srcModelExec != null) {
                b.modelExecutionConfig(srcModelExec);
            }
            ExecutionConfig srcToolExec = agent.getToolExecutionConfig();
            if (srcToolExec != null) {
                b.toolExecutionConfig(srcToolExec);
            }

            // Behavior flags + tool execution context.
            ToolExecutionContext srcToolCtx = agent.getToolExecutionContext();
            if (srcToolCtx != null) {
                b.toolExecutionContext(srcToolCtx);
            }
            b.enablePendingToolRecovery(agent.isPendingToolRecoveryEnabled());
            b.maxIncompleteTaskContinuations(agent.getMaxIncompleteTaskContinuations());
            b.checkRunning(agent.isCheckRunning());

            // Permission context (same instance — carries rules registered on the source).
            PermissionContextState srcPerm = agent.getPermissionContext();
            if (srcPerm != null) {
                b.permissionContext(srcPerm);
            }

            // Extension chains. Middlewares are the v2 surface; hooks remain for v1 carry-over.
            List<MiddlewareBase> srcMiddlewares = agent.getMiddlewares();
            if (srcMiddlewares != null && !srcMiddlewares.isEmpty()) {
                List<MiddlewareBase> copyable = filterCopyableMiddlewares(srcMiddlewares);
                boolean rebuildTaskList =
                        srcMiddlewares.stream().anyMatch(HarnessToolBindings.class::isInstance)
                                && hasTaskList(copyable);
                if (rebuildTaskList) {
                    b.enableTaskList();
                }
                if (rebuildTaskList || b.contextSources.taskContext().requirementProposals()) {
                    copyable =
                            copyable.stream()
                                    .filter(
                                            middleware ->
                                                    middleware.getClass()
                                                            != TaskReminderMiddleware.class)
                                    .toList();
                }
                b.middlewares(copyable);
            }
            List<Hook> srcHooks = agent.getHooks();
            if (srcHooks != null && !srcHooks.isEmpty()) {
                b.hooks(srcHooks);
            }

            return b;
        }

        // ---- Forwarder setters (proxy to inner + mirror) ----

        public Builder name(String name) {
            this.name = name;
            inner.name(name);
            return this;
        }

        public Builder description(String description) {
            this.description = description;
            inner.description(description);
            return this;
        }

        public Builder sysPrompt(String sysPrompt) {
            this.sysPrompt = sysPrompt;
            inner.sysPrompt(sysPrompt);
            return this;
        }

        public Builder checkRunning(boolean checkRunning) {
            this.checkRunning = checkRunning;
            inner.checkRunning(checkRunning);
            return this;
        }

        public Builder model(Model model) {
            this.model = model;
            inner.model(model);
            return this;
        }

        /**
         * Legacy eager form: resolves the identity string through {@code ModelRegistry} once
         * at build time and pins the instance — harness orchestration (subagents, memory,
         * compaction) needs a {@code Model} at build time, so the inner agent holds the
         * resolved instance rather than a lazy reference; see {@code
         * ReActAgent.Builder#model(String)} for the lazy reference mode.
         *
         * @throws IllegalArgumentException if the identity cannot be resolved at build time
         */
        public Builder model(String modelIdentity) {
            Model resolved = ModelRegistry.resolve(modelIdentity);
            this.model = resolved;
            inner.model(resolved);
            return this;
        }

        public Builder toolkit(Toolkit toolkit) {
            this.toolkit = toolkit != null ? toolkit : newDefaultToolkit();
            // Don't push to inner yet — orchestration will register harness tools on this toolkit
            // and then push the final result via inner.toolkit(...) at build() time.
            return this;
        }

        /**
         * Default toolkit for Harness agents. Uses {@link Toolkit}'s default config (parallel
         * tool execution enabled). Pass a custom {@link Toolkit} with
         * {@code ToolkitConfig.parallel(false)} to opt out.
         */
        static Toolkit newDefaultToolkit() {
            return new Toolkit();
        }

        public Builder maxIters(int maxIters) {
            this.maxIters = maxIters;
            inner.maxIters(maxIters);
            return this;
        }

        public Builder modelExecutionConfig(ExecutionConfig config) {
            this.modelExecutionConfig = config;
            inner.modelExecutionConfig(config);
            return this;
        }

        public Builder toolExecutionConfig(ExecutionConfig config) {
            this.toolExecutionConfig = config;
            inner.toolExecutionConfig(config);
            return this;
        }

        public Builder generateOptions(GenerateOptions options) {
            this.generateOptions = options;
            inner.generateOptions(options);
            return this;
        }

        public Builder hook(Hook hook) {
            if (hook != null) {
                hooks.add(hook);
                inner.hook(hook);
            }
            return this;
        }

        public Builder hooks(List<Hook> hooks) {
            if (hooks != null) {
                for (Hook h : hooks) {
                    hook(h);
                }
            }
            return this;
        }

        public Builder middleware(MiddlewareBase middleware) {
            if (middleware != null) {
                middlewares.add(middleware);
                inner.middleware(middleware);
            }
            return this;
        }

        public Builder middlewares(List<? extends MiddlewareBase> middlewareList) {
            if (middlewareList != null) {
                for (MiddlewareBase middleware : middlewareList) {
                    middleware(middleware);
                }
            }
            return this;
        }

        private static List<MiddlewareBase> filterCopyableMiddlewares(
                List<MiddlewareBase> middlewares) {
            // Keep only observable registrations from the source agent.
            List<MiddlewareBase> copyable = new ArrayList<>(middlewares.size());
            for (MiddlewareBase middleware : middlewares) {
                if (middleware != null
                        && !(middleware instanceof HarnessRuntimeMiddleware)
                        && !(middleware instanceof GracefulShutdownMiddleware)) {
                    copyable.add(middleware);
                }
            }
            return copyable;
        }

        private static boolean hasTaskList(List<MiddlewareBase> middlewares) {
            return middlewares.stream()
                    .filter(middleware -> middleware.getClass() == TaskReminderMiddleware.class)
                    .map(TaskReminderMiddleware.class::cast)
                    .anyMatch(TaskReminderMiddleware::todoEnabled);
        }

        /**
         * Snapshot backend and sandbox metadata storage. An empty main Thread imports a compatible
         * AgentScope 2.0 {@code agent_state} entry from this backend once.
         */
        public Builder stateStore(AgentStateStore stateStore) {
            this.stateStoreOverride = stateStore;
            inner.stateStore(stateStore);
            return this;
        }

        /**
         * Policy applied when an {@code agent_state} save conflicts with another writer's update.
         * Defaults to {@link ConflictPolicy#OVERWRITE}, i.e. last-writer-wins with no error.
         *
         * @param conflictPolicy the policy to apply on conflict
         * @return this builder
         */
        public Builder conflictPolicy(ConflictPolicy conflictPolicy) {
            inner.conflictPolicy(conflictPolicy);
            return this;
        }

        /**
         * Configures a distributed store that provides all storage components at once:
         * {@link AgentStateStore}, {@link io.agentscope.harness.agent.filesystem.remote.store.BaseStore},
         * {@link io.agentscope.harness.agent.sandbox.snapshot.SandboxSnapshotSpec}, and
         * {@link io.agentscope.harness.agent.sandbox.SandboxExecutionGuard}.
         *
         * <p>Explicit builder methods ({@code stateStore()}, {@code filesystem()}) take
         * precedence over the distributed store for the components they configure.
         *
         * @param store the distributed store to use
         * @return this builder
         */
        public Builder distributedStore(DistributedStore store) {
            this.distributedStore = store;
            return this;
        }

        public Builder defaultSessionId(String defaultSessionId) {
            inner.defaultSessionId(defaultSessionId);
            return this;
        }

        public Builder toolExecutionContext(ToolExecutionContext ctx) {
            inner.toolExecutionContext(ctx);
            return this;
        }

        public Builder enableMetaTool(boolean enableMetaTool) {
            this.enableMetaTool = enableMetaTool;
            return this;
        }

        /**
         * Enables recovery of orphaned tool calls when a new message arrives. Automatically
         * constructed local subagents inherit this setting unless their declaration overrides it.
         * Pending permission confirmations still require an explicit confirmation result.
         *
         * @param enable whether to synthesize error results for orphaned tool calls
         * @return this builder
         */
        public Builder enablePendingToolRecovery(boolean enable) {
            this.enablePendingToolRecovery = enable;
            inner.enablePendingToolRecovery(enable);
            return this;
        }

        public Builder enableTaskList() {
            inner.enableTaskList();
            return this;
        }

        public Builder enableTaskList(boolean enabled) {
            inner.enableTaskList(enabled);
            return this;
        }

        /**
         * Sets the maximum number of automatic incomplete-task continuation nudges per call
         * ({@code 0} disables the guard).
         */
        public Builder maxIncompleteTaskContinuations(int maxContinuations) {
            inner.maxIncompleteTaskContinuations(maxContinuations);
            return this;
        }

        public Builder maxRetries(int maxRetries) {
            inner.maxRetries(maxRetries);
            return this;
        }

        public Builder fallbackModel(Model fallbackModel) {
            inner.fallbackModel(fallbackModel);
            return this;
        }

        public Builder fallbackModel(String modelId) {
            inner.fallbackModel(modelId);
            return this;
        }

        /**
         * Sets the listener notified when the fallback model takes over from a failed primary
         * model. Delegates to the inner {@link io.agentscope.core.ReActAgent.Builder}.
         *
         * @see FailoverListener for the threading and failure contract
         */
        public Builder failoverListener(FailoverListener failoverListener) {
            inner.failoverListener(failoverListener);
            return this;
        }

        public Builder stopOnReject(boolean stopOnReject) {
            inner.stopOnReject(stopOnReject);
            return this;
        }

        public Builder permissionContext(PermissionContextState permissionContext) {
            this.permissionContextOverride = permissionContext;
            inner.permissionContext(permissionContext);
            return this;
        }

        // ---- Harness-only setters ----

        /**
         * Sets the stable identifier used as the agent's namespace key in the composite filesystem
         * (e.g. {@code [agents, <agentId>, users, <userId>, ...]}) and as {@link #getAgentId()}
         * via the inner agent. When unset, {@link #build()} falls back to {@link #name(String)}
         * for the namespace key and the inner agent keeps its generated UUID. Format contract:
         * {@link AgentBase#normalizeAgentId(String)}, validated at {@code build()} time.
         *
         * <p>You normally do not need to set this — the generated UUID is unique by default. Only
         * set it when ids are managed externally (e.g. stable namespace paths across restarts),
         * and then uniqueness is your responsibility: it is not enforced by the framework, so
         * keep the id unique among live agents at all times; duplicates can collide in filesystem
         * namespaces, state storage, and message routing.
         */
        public Builder agentId(String agentId) {
            this.agentId = agentId;
            inner.agentId(agentId);
            return this;
        }

        /**
         * Adds a marketplace / external skill repository (e.g. {@code GitSkillRepository}).
         * Repositories compose additively with workspace skills.
         */
        public Builder skillRepository(AgentSkillRepository skillRepository) {
            if (skillRepository != null) {
                this.skillRepositories.add(skillRepository);
            }
            return this;
        }

        /**
         * Replaces the current marketplace repository list with the given collection.
         */
        public Builder skillRepositories(List<AgentSkillRepository> repositories) {
            this.skillRepositories.clear();
            if (repositories != null) {
                for (AgentSkillRepository repo : repositories) {
                    if (repo != null) {
                        this.skillRepositories.add(repo);
                    }
                }
            }
            return this;
        }

        /**
         * Configures a project-global skills directory layered below marketplace and workspace
         * skills (lowest precedence).
         */
        public Builder projectGlobalSkillsDir(Path projectGlobalSkillsDir) {
            this.projectGlobalSkillsDir = projectGlobalSkillsDir;
            return this;
        }

        /**
         * Sets the workspace directory. Pass {@code null} to use the default
         * {@code ${cwd}/.agentscope/workspace}.
         */
        /**
         * Sets the workspace directory.
         *
         * <p>When left unset, the workspace is resolved at {@link #build()} time via
         * {@link HarnessAgent#resolveDefaultWorkspace()}: the {@code agentscope.workspace} system
         * property, then the {@code AGENTSCOPE_WORKSPACE} environment variable, then
         * {@code ${user.dir}/.agentscope/workspace}. Setting a value here takes precedence over
         * both the system property and the environment variable.
         *
         * @param workspace the workspace directory, or {@code null} to fall back to the resolved
         *     default
         * @return this builder
         */
        public Builder workspace(Path workspace) {
            this.workspace = workspace;
            return this;
        }

        /**
         * Sets the workspace directory from a filesystem path string.
         *
         * <p>See {@link #workspace(Path)} for the fallback behaviour when unset.
         *
         * @param path the workspace directory path, or {@code null} to fall back to the resolved
         *     default
         * @return this builder
         */
        public Builder workspace(String path) {
            if (path == null) {
                this.workspace = null;
            } else {
                String trimmed = path.strip();
                if (trimmed.isEmpty()) {
                    throw new IllegalArgumentException("workspace path must not be blank");
                }
                this.workspace = Path.of(trimmed);
            }
            return this;
        }

        public Builder environmentMemory(String environmentMemory) {
            this.environmentMemory = environmentMemory;
            return this;
        }

        /** Escape hatch: sets a custom {@link AbstractFilesystem} implementation directly. */
        public Builder abstractFilesystem(AbstractFilesystem store) {
            this.abstractFilesystem = store;
            return this;
        }

        /** Configures Mode 2 — sandbox filesystem. */
        public Builder filesystem(SandboxFilesystemSpec spec) {
            this.sandboxFilesystemSpec = spec;
            return this;
        }

        /** Configures Mode 1 — composite (non-sandbox) filesystem. */
        public Builder filesystem(RemoteFilesystemSpec spec) {
            this.remoteFilesystemSpec = spec;
            return this;
        }

        /** Configures Mode 3 — local filesystem with shell. */
        public Builder filesystem(LocalFilesystemSpec spec) {
            this.localFilesystemSpec = spec;
            return this;
        }

        /**
         * Mounts an additional {@link AbstractFilesystem} under a path prefix, alongside the
         * primary filesystem configured via {@link #filesystem(SandboxFilesystemSpec)}, {@link
         * #filesystem(RemoteFilesystemSpec)}, or {@link #filesystem(LocalFilesystemSpec)}.
         *
         * <p>When the primary filesystem is sandbox-backed, the route is applied via {@link
         * RoutedSandboxFilesystem} so {@code shell_execute} still targets the sandbox. Otherwise
         * the route is applied via {@link CompositeFilesystem}.
         *
         * @param prefix path prefix for the route (e.g. {@code "memory-stores/notes/"})
         * @param filesystem backend serving paths under {@code prefix}
         */
        public Builder filesystemRoute(String prefix, AbstractFilesystem filesystem) {
            this.filesystemRoutes.put(prefix, filesystem);
            return this;
        }

        /**
         * Overrides the default {@link CompactionMiddleware} configuration.
         * Compaction is enabled by default with {@link CompactionConfig#builder()}.build()
         * defaults (dynamic trigger based on model context window, dynamic tail preservation).
         * Use {@link #disableCompaction()} to turn it off entirely.
         */
        public Builder compaction(CompactionConfig config) {
            this.compactionConfig = config;
            this.disableCompaction = (config == null);
            return this;
        }

        /** Disables the {@link CompactionMiddleware} entirely. */
        public Builder disableCompaction() {
            this.disableCompaction = true;
            return this;
        }

        /**
         * Overrides the long-term memory pipeline configuration (flush + consolidation +
         * maintenance). When not called, {@link MemoryConfig#defaults()} is used.
         *
         * <p>Calling this method also enables long-term memory, exactly like
         * {@link #enableLongTermMemory()}: supplying a memory configuration is treated as an
         * explicit opt-in. Use {@code disableMemoryTools()} / {@code disableMemoryHooks()} to
         * narrow the enabled pipeline afterwards.
         *
         * <p>For the compaction (in-context summarization) pipeline, see
         * {@link #compaction(CompactionConfig)}.
         */
        public Builder memory(MemoryConfig config) {
            this.memoryConfig = config != null ? config : MemoryConfig.defaults();
            this.memoryConfigured = true;
            return this;
        }

        /**
         * Overrides the default {@link ToolResultEvictionMiddleware} configuration.
         * Tool result eviction is enabled by default with
         * {@link ToolResultEvictionConfig#defaults()} (trigger at 80k chars).
         * Use {@link #disableToolResultEviction()} to turn it off entirely.
         */
        public Builder toolResultEviction(ToolResultEvictionConfig config) {
            this.toolResultEvictionConfig = config;
            this.disableToolResultEviction = (config == null);
            return this;
        }

        /** Disables the {@link ToolResultEvictionMiddleware} entirely. */
        public Builder disableToolResultEviction() {
            this.disableToolResultEviction = true;
            return this;
        }

        /**
         * Disables the {@link io.agentscope.harness.agent.middleware.RepeatedFailureGuard}, which
         * by default adds a short reminder to the next model request after the model repeats the
         * same failing tool call. The guard only ever adds context; disabling it restores the
         * previous behaviour of letting the model observe repeated failures unaided.
         */
        public Builder disableRepeatedFailureGuard() {
            this.disableRepeatedFailureGuard = true;
            return this;
        }

        /** Programmatic override for {@code workspace/tools.json}. */
        public Builder toolsConfig(ToolsConfig toolsConfig) {
            this.toolsConfigOverride = toolsConfig;
            return this;
        }

        /**
         * Sets the listener for terminal MCP server registration results produced while building
         * this agent. The listener is not propagated to dynamically created subagents. Passing
         * {@code null} disables result delivery.
         */
        public Builder mcpServerRegistrationListener(
                McpServerRegistrationListener mcpServerRegistrationListener) {
            this.mcpServerRegistrationListener = mcpServerRegistrationListener;
            return this;
        }

        /** Adds a subagent declaration. */
        public Builder subagent(SubagentDeclaration declaration) {
            this.subagentDeclarations.add(declaration);
            return this;
        }

        public Builder subagents(List<SubagentDeclaration> declarations) {
            this.subagentDeclarations.addAll(declarations);
            return this;
        }

        /** Adds a fully custom subagent factory for a given agent id. */
        public Builder subagentFactory(String name, Function<String, Agent> factory) {
            return subagentFactory(name, null, factory);
        }

        /**
         * Adds a fully custom subagent factory for a given agent id, with a description shown to
         * the orchestrator. When {@code description} is null or blank, the name is used.
         *
         * <p>Use {@link #subagentFactory(SubagentDeclaration, SubagentFactory)} when the factory
         * needs the parent's {@link RuntimeContext} or declaration options such as
         * {@code persistSession}.
         */
        public Builder subagentFactory(
                String name, String description, Function<String, Agent> factory) {
            this.customSubagentFactories.add(
                    new HarnessAgentBuilderSupport.SubagentFactoryEntry(
                            name, description, rc -> factory.apply(name), null));
            return this;
        }

        /**
         * Adds a subagent whose instances are built by {@code factory} and whose spawn-time
         * behavior comes from {@code declaration}. Use this when a subagent needs a fully custom
         * instance (for example a {@link HarnessAgent} with its own middleware, tools, or model)
         * together with declaration options such as {@code persistSession}.
         *
         * <p>The subagent is registered under the declaration's name and description. Only the
         * spawn-time options are honored: {@code persistSession}, {@code mode}, {@code hidden},
         * {@code exposeToUser}, and {@code inheritParentPermissions}. Options that describe how to
         * build the instance ({@code model}, {@code tools}, {@code skills}, {@code workspace},
         * {@code steps}, ...) are ignored; configure those inside the factory, which receives the
         * parent's {@link RuntimeContext} when a new instance is needed. Persistent reuse does not
         * invoke the factory again.
         *
         * @throws IllegalArgumentException if {@code declaration} is a remote subagent ({@code
         *     url} set), which is invoked over HTTP and cannot use a local factory
         */
        public Builder subagentFactory(SubagentDeclaration declaration, SubagentFactory factory) {
            java.util.Objects.requireNonNull(declaration, "declaration");
            java.util.Objects.requireNonNull(factory, "factory");
            if (declaration.isRemote()) {
                throw new IllegalArgumentException(
                        "Remote subagent '"
                                + declaration.getName()
                                + "' cannot be combined with a custom factory");
            }
            this.customSubagentFactories.add(
                    new HarnessAgentBuilderSupport.SubagentFactoryEntry(
                            declaration.getName(),
                            declaration.getDescription(),
                            factory,
                            declaration));
            return this;
        }

        /** Sets a custom {@link TaskRepository} for background subagent execution. */
        public Builder taskRepository(TaskRepository taskRepository) {
            this.taskRepository = taskRepository;
            return this;
        }

        /**
         * Uses the execution host's inbox and tool/delegation lifecycle. The Harness then skips
         * local background tooling and its workspace bus. Register the host's tools explicitly.
         */
        public Builder executionHostHandlesAsyncWork() {
            this.executionHostHandlesAsyncWork = true;
            return this;
        }

        /**
         * Sets the {@link io.agentscope.harness.agent.bus.MessageBus} for inbox-based message delivery.
         * When set, an {@link InboxMiddleware} is automatically registered to drain the session's
         * inbox before each reasoning step.
         */
        public Builder messageBus(io.agentscope.harness.agent.bus.MessageBus messageBus) {
            this.messageBus = messageBus;
            return this;
        }

        /**
         * Enables {@link AsyncToolMiddleware} with the given timeout. Requires
         * {@link #messageBus(io.agentscope.harness.agent.bus.MessageBus)} to be set. Tool executions that
         * exceed the timeout are offloaded to the background; results are delivered via the inbox.
         */
        public Builder asyncToolTimeout(java.time.Duration timeout) {
            this.asyncToolTimeout = timeout;
            return this;
        }

        /**
         * Sets the {@link io.agentscope.harness.agent.bus.AsyncToolRegistry} for tracking async tool
         * executions. Enables stale async tool detection and cleanup in
         * {@link InboxMiddleware}. When not set, async tool lifecycle tracking is skipped.
         */
        public Builder asyncToolRegistry(
                io.agentscope.harness.agent.bus.AsyncToolRegistry registry) {
            this.asyncToolRegistry = registry;
            return this;
        }

        /** Injects an external subagent tool (typically {@code SessionsTool}). */
        public Builder externalSubagentTool(Object tool) {
            this.externalSubagentTool = tool;
            return this;
        }

        /** Sets a resolver for model name strings to {@link Model} instances for subagents. */
        public Builder modelResolver(Function<String, Model> resolver) {
            this.modelResolver = resolver;
            return this;
        }

        /**
         * Registers a capability resolver computing the per-user grant set at call entry. The
         * harness resolves before the sandbox acquire/prestage phase, so marketplace skill
         * staging materialises granted-only files; the inner delegate carries the resolved
         * {@link CapabilitySurface} without re-resolving, and harness sub-agents reuse it
         * (inherited surface).
         *
         * <p>Only an all-null surface skips trimming; any explicit dimension makes the surface
         * a complete grant enumeration (unset dimensions contribute no grants). A throwing
         * resolver aborts the call — authorization infrastructure failure is not "no grants".
         */
        public Builder capabilityResolver(CapabilityResolver resolver) {
            this.capabilityResolver = resolver;
            return this;
        }

        /**
         * Adds a custom context file (relative to workspace) loaded into the system prompt
         * alongside AGENTS.md, MEMORY.md, and KNOWLEDGE.md.
         */
        public Builder additionalContextFile(String relativePath) {
            if (relativePath != null && !relativePath.isBlank()) {
                this.additionalContextFiles.add(relativePath);
            }
            return this;
        }

        /** Sets the maximum token budget for workspace context. */
        public Builder maxContextTokens(int maxTokens) {
            this.maxContextTokens = maxTokens;
            return this;
        }

        /** The legacy XML rendering of workspace context has been removed; the current format is the only mode.
         * @deprecated No configuration is required; the legacy XML rendering no longer exists.
         */
        @Deprecated
        public Builder useLegacyXmlWorkspaceContext(boolean enabled) {
            return this;
        }

        /**
         * Enables or disables agent execution trace logging via {@link AgentTraceMiddleware}.
         * Default is {@code true}.
         */
        public Builder enableAgentTracingLog(boolean enabled) {
            this.agentTracingLogEnabled = enabled;
            return this;
        }

        /**
         * Configures the {@link ArtifactDeliveryTarget} used by the {@code deliver_artifact} tool.
         *
         * <p>When set, the generic {@link ArtifactDeliveryTool} is registered on the main agent and
         * the sandbox workspace prompt tells the model to use it to hand artifacts it produced to a
         * destination outside the sandbox. When unset (default), no delivery tool is exposed.
         *
         * <p>The tool is exposed only to the main agent — it is not propagated to automatically
         * constructed subagents, which return plain text results for the main agent to deliver.
         *
         * <p>Note: the tool reads files from the agent filesystem, so it is also suppressed when
         * {@link #disableFilesystemTools()} is used. Combining both leaves the tool
         * unregistered.
         */
        public Builder artifactDeliveryTarget(ArtifactDeliveryTarget target) {
            this.artifactDeliveryTarget = target;
            return this;
        }

        /**
         * Sets the maximum Unicode code points returned by a {@code read_file} page.
         *
         * <p>Defaults to {@link FilesystemTool#DEFAULT_MAX_READ_CHARS}. Must be at least {@link
         * FilesystemTool#DEFAULT_READ_CHARS}, which remains the page size when the tool call omits
         * {@code max_chars}. Automatically constructed subagents inherit this limit.
         *
         * @throws IllegalArgumentException if the limit is smaller than the default page size
         */
        public Builder readFileMaxChars(int maxChars) {
            if (maxChars < FilesystemTool.DEFAULT_READ_CHARS) {
                throw new IllegalArgumentException(
                        "readFileMaxChars must be at least " + FilesystemTool.DEFAULT_READ_CHARS);
            }
            this.readFileMaxChars = maxChars;
            return this;
        }

        /** Skips registration of {@link FilesystemTool}. */
        public Builder disableFilesystemTools() {
            this.disableFilesystemTools = true;
            return this;
        }

        /** Skips registration of {@link ShellExecuteTool}. */
        public Builder disableShellTool() {
            this.disableShellTool = true;
            return this;
        }

        /** Skips registration of the optional Tavily-backed {@code web_search} and {@code web_fetch} tools. */
        public Builder disableWebTools() {
            this.disableWebTools = true;
            return this;
        }

        /**
         * Supplies a custom {@link java.net.http.HttpClient} used by the built-in {@code web_fetch}
         * and {@code web_search} tools (e.g. custom proxy, TLS or HTTP version settings). When
         * unset, the tools use a default client with JDK version negotiation (HTTP/2 preferred,
         * automatic HTTP/1.1 fallback); inject an HTTP/1.1-only client here if a target server
         * fails under HTTP/2 negotiation (see issue #3101).
         */
        public Builder webHttpClient(HttpClient client) {
            this.webHttpClient = client;
            return this;
        }

        /**
         * Registers schema-only external tools on the builder toolkit (merged into the final
         * agent toolkit at {@link #build()}). Used by {@code self_hosted} environments to expose
         * hands tools that suspend for worker execution.
         */
        public Builder registerExternalSchemas(
                java.util.List<io.agentscope.core.model.ToolSchema> schemas) {
            if (schemas != null) {
                this.toolkit.registerSchemas(schemas);
            }
            return this;
        }

        /** Disables dynamic per-call skill loading from the workspace filesystem. */
        public Builder disableDynamicSkills() {
            this.disableDynamicSkills = true;
            return this;
        }

        /**
         * Skips registration of the default Layer-4 {@link
         * io.agentscope.harness.agent.skill.WorkspaceSkillRepository}. User-supplied repositories
         * and the workspace skills directory (Layer 3) are still composed; only the namespaced
         * AbstractFilesystem-backed source is omitted.
         */
        public Builder disableDefaultWorkspaceSkills() {
            this.disableDefaultWorkspaceSkills = true;
            return this;
        }

        /**
         * Enables the agent-callable {@code skill_manage} tool so the agent can create / edit /
         * patch / archive its own skills in the workspace, and upgrades the workspace skill
         * repository to a writable variant.
         */
        public Builder enableSkillManageTool(SkillManageConfig config) {
            this.skillManageToolEnabled = true;
            this.skillManageConfig = config != null ? config : SkillManageConfig.defaults();
            return this;
        }

        /** Shorthand for {@link #enableSkillManageTool(SkillManageConfig)} with default config. */
        public Builder enableSkillManageTool(boolean autoPromote) {
            return enableSkillManageTool(
                    SkillManageConfig.builder().autoPromote(autoPromote).build());
        }

        /**
         * Configures the runtime promotion gate + visibility filter chain.
         */
        public Builder enableSkillPromotionGate(
                SkillPromotionGate gate, SkillVisibilityFilter visibilityFilter) {
            this.promotionGate = gate;
            this.visibilityFilter = visibilityFilter;
            return this;
        }

        /** Sets the deployment environment label used by {@code EnvironmentFilter}. */
        public Builder environment(String env) {
            this.environment = env != null ? env : "prod";
            return this;
        }

        /** Enables the background skill curator. Requires {@link #enableSkillManageTool}. */
        public Builder enableSkillCurator(SkillCuratorConfig config) {
            this.skillCuratorEnabled = true;
            this.skillCuratorConfig = config != null ? config : SkillCuratorConfig.defaults();
            return this;
        }

        /**
         * Enables plan mode (read-only design phase) with {@code plan_enter}/{@code plan_write}/
         * {@code plan_exit} tools and a {@code PlanModeMiddleware} that enforces read-only tools
         * while plan mode is active.
         */
        public Builder enablePlanMode() {
            return enablePlanMode(true);
        }

        public Builder enablePlanMode(boolean enabled) {
            this.planModeEnabled = enabled;
            return this;
        }

        public Builder planFileDirectory(String dir) {
            if (dir != null && !dir.isBlank()) {
                this.planFileDir = dir;
            }
            return this;
        }

        /**
         * Allows the shell tool ({@code execute}) to run while plan mode is active. By default plan
         * mode is strictly read-only and the shell is denied (it is dual-use and cannot be
         * classified as read-only by name). Opt in when shell-based investigation (e.g.
         * {@code cat}/{@code grep}/{@code git log}) is needed to produce a realistic plan; the plan
         * banner instructs the model to keep shell usage read-only. Writes still flow through the
         * (denied) file-editing tools. Prefer pairing this with a sandboxed filesystem.
         */
        public Builder allowShellInPlanMode() {
            return allowShellInPlanMode(true);
        }

        public Builder allowShellInPlanMode(boolean allowed) {
            this.planModeAllowShell = allowed;
            return this;
        }

        public Builder skillFilter(io.agentscope.core.skill.SkillFilter filter) {
            this.skillFilter = filter;
            return this;
        }

        public Builder skillsEnabled(boolean enabled) {
            this.skillFilter =
                    enabled
                            ? io.agentscope.core.skill.SkillFilter.all()
                            : io.agentscope.core.skill.SkillFilter.none();
            return this;
        }

        public Builder enableSkills(String... skillNames) {
            this.skillFilter = io.agentscope.core.skill.SkillFilter.only(skillNames);
            return this;
        }

        public Builder disableSkills(String... skillNames) {
            this.skillFilter = io.agentscope.core.skill.SkillFilter.except(skillNames);
            return this;
        }

        public Builder disableDynamicSubagents() {
            this.disableDynamicSubagents = true;
            return this;
        }

        /**
         * Enables Harness-owned long-term memory: registers {@code memory_search} /
         * {@code memory_get} / {@code memory_save}, runs the memory flush and background
         * consolidation, and injects {@code MEMORY.md} plus Memory Recall / Persistence guidance
         * into the workspace context.
         *
         * <p>Long-term memory is off by default. Applications opt in explicitly; the native
         * Thread journal ({@code thread_search} / {@code thread_history} / {@code thread_list})
         * is independent of this switch and stays available while journaling is enabled.
         */
        public Builder enableLongTermMemory() {
            this.enableLongTermMemory = true;
            return this;
        }

        /**
         * Skips registration of {@code memory_search} / {@code memory_get} / {@code memory_save} /
         * {@code thread_search}, and omits matching Memory Recall / tool-based Persistence
         * guidance from the workspace system prompt. Only meaningful together with {@link
         * #enableLongTermMemory()}; the Thread tools remain opt-out even when long-term memory is
         * disabled.
         */
        public Builder disableMemoryTools() {
            this.disableMemoryTools = true;
            return this;
        }

        /**
         * Disables memory flush + background consolidation, and removes the "automatically
         * extracted" Persistence line from the workspace system prompt. Combined with {@link
         * #disableMemoryTools()}, also skips {@code MEMORY.md} injection into
         * the reference materials in {@code HARNESS_CONTEXT}. Only meaningful together with {@link
         * #enableLongTermMemory()}.
         */
        public Builder disableMemoryHooks() {
            this.disableMemoryHooks = true;
            return this;
        }

        /** @deprecated Transcript persistence is part of the native journal. */
        @Deprecated
        public Builder disableTranscript() {
            return this;
        }

        /** @deprecated Session persistence remains enabled; this method is retained as a no-op. */
        @Deprecated
        public Builder disableSessionPersistence() {
            return this;
        }

        public Builder disableWorkspaceContext() {
            this.disableWorkspaceContext = true;
            return this;
        }

        public Builder disableAtPathExpansion() {
            this.disableAtPathExpansion = true;
            return this;
        }

        public Builder disableSubagents() {
            this.disableSubagents = true;
            return this;
        }

        public Builder disableToolsConfig() {
            this.disableToolsConfig = true;
            return this;
        }

        /**
         * Marks this build as a leaf subagent (no nested subagent orchestration). Package-private
         * because only {@link HarnessAgentBuilderSupport} subagent factories should mark agents
         * as leaves.
         */
        Builder asLeafSubagent() {
            this.leafSubagent = true;
            return this;
        }

        /**
         * Builds the subagent entries (general-purpose + declared + custom factories) without
         * constructing the full agent. Useful for callers that need to extract subagent factories
         * up front (for example to mount them on a session router).
         */
        public List<SubagentEntry> buildSubagentEntries(Path resolvedWorkspace) {
            return HarnessAgentBuilderSupport.buildSubagentEntries(this, resolvedWorkspace, null);
        }

        public List<SubagentEntry> buildSubagentEntries(
                Path resolvedWorkspace, SandboxBackedFilesystem sandboxFs) {
            return HarnessAgentBuilderSupport.buildSubagentEntries(
                    this, resolvedWorkspace, sandboxFs);
        }

        /**
         * Builds a fresh runtime from this reusable configuration. Configure the builder before
         * sharing it; builds are serialized, while the resulting agents can execute concurrently.
         * If a build fails, auto-wired state-store and filesystem configuration is restored so
         * the same builder can be corrected and reused.
         */
        public synchronized HarnessAgent build() {
            var configuredMessageBus = messageBus;
            var configuredAsyncToolRegistry = asyncToolRegistry;
            var configuredStateStoreOverride = stateStoreOverride;
            var configuredRemoteStore =
                    remoteFilesystemSpec != null ? remoteFilesystemSpec.store() : null;
            var configuredSandboxSnapshotSpec =
                    sandboxFilesystemSpec != null
                            ? sandboxFilesystemSpec.getSnapshotSpecOverride()
                            : null;
            var configuredSandboxExecutionGuard =
                    sandboxFilesystemSpec != null
                            ? sandboxFilesystemSpec.getExecutionGuard()
                            : null;
            var successfulBuild = false;
            try {
                var agent = buildInstance(inner.copy());
                successfulBuild = true;
                return agent;
            } finally {
                // Workspace-derived collaborators belong to this build's filesystem, especially
                // when sandbox bindings or workspace indexes have per-agent lifetimes.
                messageBus = configuredMessageBus;
                asyncToolRegistry = configuredAsyncToolRegistry;
                if (!successfulBuild) {
                    stateStoreOverride = configuredStateStoreOverride;
                    if (remoteFilesystemSpec != null) {
                        remoteFilesystemSpec.restoreAutoInjectedStore(configuredRemoteStore);
                    }
                    if (sandboxFilesystemSpec != null) {
                        sandboxFilesystemSpec
                                .snapshotSpec(configuredSandboxSnapshotSpec)
                                .executionGuard(configuredSandboxExecutionGuard);
                    }
                }
            }
        }

        private static void captureFrameworkTools(
                Toolkit toolkit, Set<String> inheritedNames, Map<String, AgentTool> bindings) {
            for (String name : toolkit.getToolNames()) {
                if (!inheritedNames.contains(name)) {
                    bindings.put(name, toolkit.getTool(name));
                }
            }
        }

        private String resolveAgentId() {
            String normalized = AgentBase.normalizeAgentId(agentId);
            return normalized != null
                    ? normalized
                    : (name != null && !name.isBlank() ? name : "ReActAgent");
        }

        private HarnessAgent buildInstance(ReActAgent.Builder inner) {
            // Shared by the compaction trigger and the final request compiler; learns from
            // provider overflow errors when a model reports no window.
            LearnedContextWindows learnedWindows = new LearnedContextWindows();
            // Toolkit deep-copy: each agent gets its own toolkit so harness-registered tools and
            // user-registered tools never bleed across builds.
            Toolkit agentToolkit = this.toolkit.copy();
            Set<String> inheritedToolNames = agentToolkit.getToolNames();

            // ---- Validation ----
            int specCount = 0;
            if (sandboxFilesystemSpec != null) specCount++;
            if (remoteFilesystemSpec != null) specCount++;
            if (localFilesystemSpec != null) specCount++;
            if (specCount > 1) {
                throw new IllegalStateException(
                        "At most one of sandboxFilesystemSpec, remoteFilesystemSpec,"
                                + " localFilesystemSpec may be configured");
            }
            if (abstractFilesystem != null && specCount > 0) {
                throw new IllegalStateException(
                        "abstractFilesystem() is an escape hatch and is mutually exclusive with"
                                + " filesystem(...) specs");
            }
            Path resolvedWorkspace = workspace != null ? workspace : resolveDefaultWorkspace();
            // Validate before any component consumes the id (state dirs, filesystem namespaces,
            // message-bus wake-up keys). Note: the name fallback is not validated — name has
            // never been constrained, and validating it here would break existing users.
            String resolvedAgentId = resolveAgentId();
            // ---- DistributedStore auto-wiring ----
            // distributedStore provides storage components; filesystem mode is user's choice.
            // Priority: explicit builder methods > distributedStore > workspace defaults
            if (distributedStore != null) {
                if (stateStoreOverride == null) {
                    stateStoreOverride = distributedStore.agentStateStore();
                }
                if (remoteFilesystemSpec != null) {
                    remoteFilesystemSpec.injectStoreIfAbsent(distributedStore.baseStore());
                }
                if (sandboxFilesystemSpec != null) {
                    if (sandboxFilesystemSpec.getSnapshotSpecOverride() == null) {
                        sandboxFilesystemSpec.snapshotSpec(distributedStore.sandboxSnapshotSpec());
                    }
                    SandboxExecutionGuard storeGuard = distributedStore.sandboxExecutionGuard();
                    if (sandboxFilesystemSpec.getExecutionGuard() == null) {
                        sandboxFilesystemSpec.executionGuard(storeGuard);
                    }
                }
                if (messageBus == null) {
                    messageBus = distributedStore.messageBus();
                }
                if (asyncToolRegistry == null) {
                    asyncToolRegistry = distributedStore.asyncToolRegistry();
                }
            }

            if (executionHostHandlesAsyncWork
                    && (messageBus != null
                            || asyncToolTimeout != null
                            || asyncToolRegistry != null
                            || teamsModeClient != null
                            || taskRepository != null
                            || !subagentDeclarations.isEmpty()
                            || !customSubagentFactories.isEmpty()))
                throw new IllegalArgumentException(
                        "Register asynchronous tools and subagents with the execution host");

            PeriodicGate periodicGate =
                    distributedStore != null
                            ? new StoreBackedPeriodicGate(distributedStore.baseStore())
                            : new LocalPeriodicGate();

            AgentStateStore effectiveSession = stateStoreOverride;
            IsolationScope fsIsolationScope = IsolationScope.USER;
            if (remoteFilesystemSpec != null && remoteFilesystemSpec.getIsolationScope() != null) {
                fsIsolationScope = remoteFilesystemSpec.getIsolationScope();
            } else if (sandboxFilesystemSpec != null
                    && sandboxFilesystemSpec.getIsolationScope() != null) {
                fsIsolationScope = sandboxFilesystemSpec.getIsolationScope();
            } else if (localFilesystemSpec != null
                    && localFilesystemSpec.getIsolationScope() != null) {
                fsIsolationScope = localFilesystemSpec.getIsolationScope();
            }
            NamespaceFactory nsFactory = fsIsolationScope.toNamespaceFactory();
            // Keep the 2.0 state location available while a main Thread is empty. ReActAgent reads
            // it once and commits the imported baseline into the Thread journal.
            if (effectiveSession == null) {
                effectiveSession = new JsonFileAgentStateStore(defaultStateDir(resolvedAgentId));
            }
            inner.stateStore(effectiveSession);

            if (!journalEnabled
                    && remoteFilesystemSpec != null
                    && isLocalSession(effectiveSession)) {
                throw new IllegalStateException(
                        "filesystem(RemoteFilesystemSpec) is designed for distributed /"
                            + " multi-replica deployments, but the effective AgentStateStore is a"
                            + " local in-process implementation (JsonFileAgentStateStore /"
                            + " InMemoryAgentStateStore). Configure a distributed AgentStateStore"
                            + " (for example RedisAgentStateStore) via .stateStore(...) or use"
                            + " .distributedStore(...).");
            }
            if (!journalEnabled)
                inner.actionObserver(new StateStoreActionObserver(effectiveSession));
            AbstractFilesystem filesystem =
                    HarnessAgentBuilderSupport.resolveFilesystem(
                            this, resolvedWorkspace, resolvedAgentId, nsFactory);

            // ---- Sandbox integration ----
            SandboxLifecycleMiddleware sandboxLifecycleMw = null;
            SandboxContext defaultSandboxContext = null;
            SandboxBackedFilesystem capturedSandboxFs = null;
            if (sandboxFilesystemSpec != null) {
                if (sandboxFilesystemSpec.getIsolationScope() == IsolationScope.GLOBAL
                        && !leafSubagent
                        && !disableSubagents
                        && model != null) {
                    throw new IllegalStateException(
                            "GLOBAL sandbox isolation cannot be combined with subagents: a child"
                                    + " spawned inside the parent call would block on the lease the"
                                    + " parent already holds. Use USER/SESSION/AGENT isolation or"
                                    + " disableSubagents()");
                }
                // The journal must remain available even after the sandbox has been released.
                AbstractFilesystem journalFilesystem = null;
                if (journalEnabled && threadJournalStore == null) {
                    SandboxJournalBinding shared =
                            distributedStore != null
                                    ? new SandboxJournalBinding(
                                            distributedStore.baseStore(), null, fsIsolationScope)
                                    : inheritedSandboxJournal;
                    journalFilesystem =
                            shared != null
                                    ? new RemoteFilesystemSpec(shared.store())
                                            .isolationScope(shared.isolationScope())
                                            .sandboxJournalFilesystem(
                                                    resolvedAgentId, shared.parentAgentId())
                                    : filesystem;
                }
                capturedSandboxFs = new SandboxBackedFilesystem(journalFilesystem);
                filesystem =
                        filesystemRoutes.isEmpty()
                                ? capturedSandboxFs
                                : new RoutedSandboxFilesystem(capturedSandboxFs, filesystemRoutes);

                defaultSandboxContext = sandboxFilesystemSpec.toSandboxContext(resolvedWorkspace);

                if (isLocalSession(effectiveSession)) {
                    log.warn(
                            "[harness] Sandbox mode is using a local AgentStateStore ({})."
                                    + " Sandbox state will not survive JVM restarts and cannot be"
                                    + " shared across instances. For production, configure a"
                                    + " distributed AgentStateStore via .stateStore(...).",
                            effectiveSession.getClass().getSimpleName());
                }

                SessionSandboxStateStore stateStore =
                        new SessionSandboxStateStore(effectiveSession, resolvedAgentId);
                // Default to a JVM-local guard so same-slot concurrent calls (e.g. two requests on
                // one sessionId) serialise their acquire/persist window instead of racing on the
                // shared state slot (issue #2800). Multi-instance deployments override this with a
                // distributed guard via the spec or a DistributedStore.
                SandboxExecutionGuard executionGuard =
                        sandboxFilesystemSpec.getExecutionGuard() != null
                                ? sandboxFilesystemSpec.getExecutionGuard()
                                : SandboxExecutionGuard.defaultInProcess();
                SandboxManager sandboxManager =
                        new SandboxManager(
                                defaultSandboxContext.getClient(),
                                stateStore,
                                resolvedAgentId,
                                executionGuard);
                sandboxLifecycleMw =
                        new SandboxLifecycleMiddleware(sandboxManager, capturedSandboxFs);
            } else if (!filesystemRoutes.isEmpty()) {
                filesystem = withFilesystemRoutes(filesystem, filesystemRoutes);
            }
            WorkspaceManager wsManager =
                    WorkspaceManager.withNamespace(resolvedWorkspace, filesystem, nsFactory);
            wsManager.validate();

            ThreadJournalStore effectiveThreadJournalStore = threadJournalStore;
            if (journalEnabled && effectiveThreadJournalStore == null) {
                effectiveThreadJournalStore = new WorkspaceThreadJournalStore(wsManager);
            }

            final AbstractFilesystem sharedFilesystemRef = filesystem;
            final Path capturedWorkspace = resolvedWorkspace;
            BiFunction<String, String, WorkspaceManager> workspaceFactoryFn =
                    (uid, sid) -> {
                        RuntimeContext bakedRc =
                                HarnessAgentBuilderSupport.buildBakedRuntimeContext(uid, sid);
                        NamespaceFactory ctxNs =
                                rc -> (uid == null || uid.isBlank()) ? List.of() : List.of(uid);
                        AbstractFilesystem ctxFs =
                                new io.agentscope.harness.agent.filesystem.BakedContextFilesystem(
                                        sharedFilesystemRef, bakedRc);
                        return WorkspaceManager.withNamespace(capturedWorkspace, ctxFs, ctxNs);
                    };

            // ---- MessageBus / AsyncToolRegistry: workspace defaults ----
            // Control data must remain available after a call releases its sandbox.
            AbstractFilesystem controlFilesystem = filesystem;
            if (!executionHostHandlesAsyncWork
                    && capturedSandboxFs != null
                    && (messageBus == null || asyncToolRegistry == null)) {
                AbstractFilesystem hostControlFilesystem =
                        new LocalFilesystem(resolvedWorkspace, true);
                controlFilesystem =
                        filesystemRoutes.isEmpty()
                                ? hostControlFilesystem
                                : withFilesystemRoutes(hostControlFilesystem, filesystemRoutes);
            }
            if (!executionHostHandlesAsyncWork && messageBus == null && controlFilesystem != null) {
                messageBus =
                        new io.agentscope.harness.agent.bus.WorkspaceMessageBus(
                                controlFilesystem, ".agentscope/bus");
            }
            if (!executionHostHandlesAsyncWork
                    && asyncToolRegistry == null
                    && controlFilesystem != null) {
                asyncToolRegistry =
                        new io.agentscope.harness.agent.bus.WorkspaceAsyncToolRegistry(
                                controlFilesystem, ".agentscope/bus/async-tools");
            }

            // Long-term memory is opt-in. Fold the opt-in into the existing disable flags so the
            // middleware, hooks, and tool registration all read one effective state. Supplying an
            // explicit MemoryConfig counts as opting in.
            boolean memoryEnabled = enableLongTermMemory || memoryConfigured;
            boolean effectiveDisableMemoryTools = !memoryEnabled || disableMemoryTools;
            boolean effectiveDisableMemoryHooks = !memoryEnabled || disableMemoryHooks;

            // ---- Middlewares ----
            inner.middleware(new ContextConventionsMiddleware());
            if (sandboxLifecycleMw != null) {
                inner.middleware(sandboxLifecycleMw);
            }
            if (agentTracingLogEnabled) {
                inner.middleware(new AgentTraceMiddleware());
            }
            boolean artifactDeliveryEnabled =
                    artifactDeliveryTarget != null && !disableFilesystemTools;
            if (!disableWorkspaceContext) {
                WorkspaceContextMiddleware markdownMw =
                        new WorkspaceContextMiddleware(
                                wsManager,
                                name != null ? name : "ReActAgent",
                                environmentMemory,
                                maxContextTokens,
                                effectiveDisableMemoryTools,
                                effectiveDisableMemoryHooks);
                markdownMw.setAdditionalContextFiles(additionalContextFiles);
                markdownMw.setArtifactDeliveryEnabled(artifactDeliveryEnabled);
                inner.middleware(markdownMw);
            }
            if (!disableAtPathExpansion) {
                inner.middleware(new AtPathExpansionMiddleware(wsManager));
            }
            if (journalEnabled) {
                inner.journalAgentId(resolvedAgentId);
                inner.threadJournalStore(effectiveThreadJournalStore);
            }
            Model memoryModel = memoryConfig.model() != null ? memoryConfig.model() : model;
            if (memoryModel != null && !effectiveDisableMemoryHooks) {
                // Flush middleware gets the dedicated config model only (may be null): without
                // one it resolves the executing agent's per-call model at flush time. The
                // consolidator below still uses the resolved memoryModel.
                IsolationScope effectiveIsolationScope = fsIsolationScope;

                String effectiveFlushPrompt =
                        memoryConfig.flushPrompt() != null
                                ? memoryConfig.flushPrompt()
                                : MemoryFlushManager.DEFAULT_FLUSH_PROMPT;
                inner.middleware(
                        new MemoryFlushMiddleware(
                                wsManager,
                                memoryConfig.model(),
                                effectiveFlushPrompt,
                                memoryConfig.flushTrigger(),
                                effectiveIsolationScope,
                                periodicGate));

                String effectiveConsolidationPrompt =
                        memoryConfig.consolidationPrompt() != null
                                ? memoryConfig.consolidationPrompt()
                                : MemoryConsolidator.DEFAULT_CONSOLIDATION_PROMPT;
                MemoryConsolidator consolidator =
                        new MemoryConsolidator(
                                wsManager,
                                memoryModel,
                                effectiveConsolidationPrompt,
                                memoryConfig.consolidationMaxTokens(),
                                distributedStore != null ? distributedStore.baseStore() : null);
                inner.middleware(
                        new MemoryMaintenanceMiddleware(
                                wsManager,
                                consolidator,
                                memoryConfig.dailyFileRetentionDays(),
                                memoryConfig.consolidationMinGap(),
                                effectiveIsolationScope,
                                periodicGate));
            }
            CompactionMiddleware compactionHook = null;
            if (!disableCompaction && compactionConfig != null) {
                Model compactionModel =
                        compactionConfig.getModel() != null ? compactionConfig.getModel() : model;
                if (compactionModel != null) {
                    // The middleware receives the dedicated config model only (may be null):
                    // without one it resolves the executing agent's per-call model at compaction
                    // time. The gate above still requires a dedicated or default model to exist.
                    compactionHook =
                            new CompactionMiddleware(
                                    wsManager,
                                    compactionConfig.getModel(),
                                    compactionConfig,
                                    learnedWindows,
                                    memoryEnabled,
                                    memoryConfig.flushPrompt(),
                                    filesystem,
                                    disableMemoryTools || !journalEnabled
                                            ? null
                                            : effectiveThreadJournalStore,
                                    resolvedAgentId);
                    inner.middleware(compactionHook.overflowRecovery());
                    if (compactionConfig.isCompactContextEnabled()) {
                        agentToolkit.registerTool(new CompactContextTool());
                    }
                }
            }
            ToolResultEvictionMiddleware contextEviction =
                    !disableToolResultEviction && toolResultEvictionConfig != null
                            ? new ToolResultEvictionMiddleware(filesystem, toolResultEvictionConfig)
                            : null;
            if (!disableRepeatedFailureGuard) {
                inner.middleware(new io.agentscope.harness.agent.middleware.RepeatedFailureGuard());
            }
            inner.enableTaskRequirements(contextSources.taskContext().requirementProposals());
            inner.modelRequestPreparer(
                    new HarnessContextBuilder(
                            contextPolicy,
                            compactionHook,
                            contextEviction,
                            contextSources,
                            contextSelectionPolicy,
                            learnedWindows));
            InboxMiddleware inboxMw = null;
            if (messageBus != null) {
                inboxMw = new InboxMiddleware(messageBus, 100, asyncToolRegistry, null);
                inner.middleware(inboxMw);
            }

            TeamsMiddleware capturedTeamsMw = null;
            if (teamsModeClient != null && teamsModeContext != null) {
                TeamsMiddleware teamsMw = new TeamsMiddleware(teamsModeClient, teamsModeContext);
                if (messageBus != null) {
                    teamsMw.wireMessageBus(messageBus, resolvedAgentId);
                }
                teamsMw.bindSession(teamsModeSessionId);
                inner.middleware(teamsMw);
                for (Object t : teamsMw.getTools()) {
                    agentToolkit.registerTool(t);
                }
                capturedTeamsMw = teamsMw;
            }

            Object capturedSubagentMw = null;
            boolean localSubagents =
                    !executionHostHandlesAsyncWork
                            && !leafSubagent
                            && !disableSubagents
                            && model != null;
            if (localSubagents) {
                if (filesystem != null && !disableDynamicSubagents) {
                    DynamicSubagentsMiddleware dynMw =
                            HarnessAgentBuilderSupport.buildDynamicSubagentsMiddleware(
                                    this, wsManager, resolvedWorkspace, capturedSandboxFs);
                    if (dynMw != null) {
                        if (messageBus != null) {
                            SubagentsMiddleware.wireMessageBus(
                                    dynMw.getTaskRepository(), messageBus, resolvedAgentId);
                        }
                        inner.middleware(dynMw);
                        for (Object t : dynMw.getTools()) {
                            agentToolkit.registerTool(t);
                        }
                        capturedSubagentMw = dynMw;
                    }
                } else {
                    SubagentsMiddleware subagentsMw =
                            HarnessAgentBuilderSupport.buildSubagentsMiddleware(
                                    this, wsManager, resolvedWorkspace, capturedSandboxFs);
                    if (subagentsMw != null) {
                        if (messageBus != null) {
                            subagentsMw.wireMessageBus(messageBus, resolvedAgentId);
                        }
                        inner.middleware(subagentsMw);
                        for (Object t : subagentsMw.getTools()) {
                            agentToolkit.registerTool(t);
                        }
                        capturedSubagentMw = subagentsMw;
                    }
                }
            }

            if (messageBus != null && asyncToolTimeout != null) {
                inner.middleware(
                        new AsyncToolMiddleware(messageBus, asyncToolTimeout, asyncToolRegistry));
            }
            if (inboxMw != null) {
                TaskRepository waitTaskRepo = null;
                if (capturedSubagentMw instanceof SubagentsMiddleware sm) {
                    waitTaskRepo = sm.getTaskRepository();
                } else if (capturedSubagentMw instanceof DynamicSubagentsMiddleware dsm) {
                    waitTaskRepo = dsm.getTaskRepository();
                }
                if (waitTaskRepo instanceof WorkspaceTaskRepository) {
                    inboxMw.deferSubagentTaskHints();
                }
                io.agentscope.harness.agent.tool.WaitAsyncResultsTool waitTool =
                        new io.agentscope.harness.agent.tool.WaitAsyncResultsTool(
                                messageBus, waitTaskRepo);
                if (capturedTeamsMw != null) {
                    TeamsMiddleware teamsForWait = capturedTeamsMw;
                    waitTool.setExternalWorkProbe(teamsForWait::hasOutstandingTeamWork);
                }
                agentToolkit.registerTool(waitTool);
            }

            // ---- Toolkit (memory / filesystem / shell tools) ----
            if (!effectiveDisableMemoryTools) {
                agentToolkit.registerTool(new MemorySearchTool(wsManager));
                agentToolkit.registerTool(new MemoryGetTool(wsManager));
                agentToolkit.registerTool(new MemorySaveTool(wsManager));
            }
            // Thread tools expose the native journal, not long-term memory; they stay available
            // unless explicitly opted out.
            if (journalEnabled && !disableMemoryTools) {
                agentToolkit.registerTool(new ThreadHistoryTool(effectiveThreadJournalStore));
            }
            WorkspacePathNormalizer pathNormalizer;
            if (filesystem instanceof OverlayFilesystem ov
                    && ov.getUpper() instanceof LocalFilesystemWithShell) {
                // Local overlay mode. ShellAwareOverlay is instanceof AbstractSandboxFilesystem,
                // so this branch must come before the sandbox check below to avoid using the
                // sandbox "/workspace" prefix for real host paths.
                // Only strip the workspace prefix — NOT the project prefix. Project absolute
                // paths are handled correctly by the ROOTED pathPolicy, and stripping them
                // would produce relative paths whose lower-layer virtual entries (/src/...)
                // then fail in the upper layer's ROOTED check.
                pathNormalizer =
                        WorkspacePathNormalizer.of(
                                resolvedWorkspace.toAbsolutePath().toString(), nsFactory);
            } else if (filesystem instanceof AbstractSandboxFilesystem) {
                pathNormalizer =
                        WorkspacePathNormalizer.forSandbox(
                                defaultSandboxContext != null
                                        ? defaultSandboxContext.getWorkspaceSpec().getRoot()
                                        : ShellPathPolicy.SANDBOX_WORKSPACE_PREFIX);
            } else {
                pathNormalizer =
                        WorkspacePathNormalizer.of(resolvedWorkspace.toAbsolutePath().toString());
            }
            CompactionConfig.TruncateArgsConfig activeTruncateArgs =
                    !disableCompaction && compactionConfig != null
                            ? compactionConfig.getTruncateArgsConfig()
                            : null;
            if (!disableFilesystemTools) {
                agentToolkit.registerTool(
                        new FilesystemTool(
                                filesystem, pathNormalizer, readFileMaxChars, activeTruncateArgs));
            }
            if (artifactDeliveryEnabled) {
                agentToolkit.registerTool(
                        new ArtifactDeliveryTool(
                                filesystem, pathNormalizer, artifactDeliveryTarget));
            }
            if (!disableShellTool
                    && FilesystemUtils.primaryBackend(filesystem)
                            instanceof AbstractSandboxFilesystem sandbox) {
                agentToolkit.registerTool(new ShellExecuteTool(sandbox, activeTruncateArgs));
            }
            if (!disableWebTools) {
                if (webHttpClient != null) {
                    agentToolkit.registerTool(new WebTools.WebFetchTool(webHttpClient));
                    agentToolkit.registerTool(new WebTools.WebSearchTool(webHttpClient));
                } else {
                    agentToolkit.registerTool(new WebTools.WebFetchTool());
                    agentToolkit.registerTool(new WebTools.WebSearchTool());
                }
            }

            // ---- Plan mode (read-only design phase) ----
            PlanModeManager planModeManager = null;
            if (planModeEnabled) {
                planModeManager = new PlanModeManager(wsManager, planFileDir);
                agentToolkit.registerTool(new PlanModeTools.PlanEnterTool(planModeManager));
                agentToolkit.registerTool(new PlanModeTools.PlanWriteTool(planModeManager));
                agentToolkit.registerTool(new PlanModeTools.PlanExitTool(planModeManager));
                final Toolkit roToolkit = agentToolkit;
                java.util.Set<String> planExtraAllowed =
                        planModeAllowShell
                                ? java.util.Set.of(ShellExecuteTool.NAME)
                                : java.util.Set.of();
                inner.middleware(
                        new io.agentscope.harness.agent.middleware.PlanModeMiddleware(
                                planModeManager,
                                toolName -> {
                                    AgentTool t = roToolkit.getTool(toolName);
                                    return t != null && t.isReadOnly();
                                },
                                planExtraAllowed));
            }

            Map<String, AgentTool> frameworkTools = new LinkedHashMap<>();
            captureFrameworkTools(agentToolkit, inheritedToolNames, frameworkTools);
            // ---- workspace/tools.json: MCP servers + allow/deny filter ----
            ToolsConfig resolvedToolsConfig = null;
            if (!disableToolsConfig) {
                if (toolsConfigOverride != null) {
                    resolvedToolsConfig = toolsConfigOverride;
                } else if (wsManager != null) {
                    resolvedToolsConfig = ToolsConfigLoader.load(wsManager).orElse(null);
                }
            }
            if (resolvedToolsConfig != null) {
                McpServerRegistrar.register(
                        agentToolkit,
                        resolvedToolsConfig.getMcpServers(),
                        mcpServerRegistrationListener);
            }

            Set<String> externalToolNames = agentToolkit.getToolNames();

            // ---- Skills ----
            List<AgentSkillRepository> orderedSkillRepos =
                    HarnessAgentBuilderSupport.composeSkillRepositories(
                            this, wsManager, filesystem);

            // ---- Skill self-learning: writable workspace skills + skill_manage tool ----
            SkillPromoter pendingSkillPromoter = null;
            SkillUsageStore pendingSkillUsageStore = null;
            SkillCurator pendingSkillCurator = null;
            SkillAuditLog pendingSkillAuditLog = null;
            if (skillManageToolEnabled && filesystem != null) {
                SkillManageConfig smConfig =
                        skillManageConfig != null
                                ? skillManageConfig
                                : SkillManageConfig.defaults();
                WorkspaceSkillRepository mainWritableRepo = null;
                for (int i = orderedSkillRepos.size() - 1; i >= 0; i--) {
                    AgentSkillRepository r = orderedSkillRepos.get(i);
                    // The default Layer-4 repo (composeSkillRepositories) is a read-only
                    // WorkspaceSkillRepository pointed at "skills". Replace it with a
                    // writable one pointed at the configured main dir so skill_manage can
                    // persist.
                    if (r instanceof WorkspaceSkillRepository wsr && !wsr.isWriteable()) {
                        mainWritableRepo =
                                new WorkspaceSkillRepository(
                                        filesystem, smConfig.mainDir(), "workspace-writable");
                        orderedSkillRepos.set(i, mainWritableRepo);
                        break;
                    }
                }
                if (mainWritableRepo == null) {
                    mainWritableRepo =
                            new WorkspaceSkillRepository(
                                    filesystem, smConfig.mainDir(), "workspace-writable");
                    orderedSkillRepos.add(mainWritableRepo);
                }
                WorkspaceSkillRepository draftsWritableRepo =
                        new WorkspaceSkillRepository(
                                filesystem, smConfig.draftsDir(), "workspace-drafts");
                SkillUsageStore usageStore =
                        distributedStore != null
                                ? SkillUsageStore.baseStore(distributedStore.baseStore())
                                : new SkillUsageStore(filesystem);
                SkillAuditLog auditLog = new SkillAuditLog(filesystem, wsManager);
                SkillManageTool skillManageTool =
                        new SkillManageTool(
                                mainWritableRepo,
                                draftsWritableRepo,
                                smConfig,
                                usageStore,
                                auditLog);
                pendingSkillAuditLog = auditLog;
                agentToolkit.registerAgentTool(skillManageTool);
                agentToolkit.registerAgentTool(new ProposeSkillTool(skillManageTool));
                inner.middleware(
                        new io.agentscope.harness.agent.middleware.SkillUsageMiddleware(
                                usageStore));

                pendingSkillPromoter =
                        new SkillPromoter(
                                draftsWritableRepo,
                                mainWritableRepo,
                                wsManager,
                                usageStore,
                                promotionGate != null ? promotionGate : new RejectAllGate(),
                                smConfig.draftsDir(),
                                smConfig.mainDir(),
                                auditLog);
                pendingSkillUsageStore = usageStore;

                if (skillCuratorEnabled) {
                    SkillCurator curator =
                            new SkillCurator(
                                    filesystem,
                                    usageStore,
                                    mainWritableRepo,
                                    skillCuratorConfig != null
                                            ? skillCuratorConfig
                                            : SkillCuratorConfig.defaults(),
                                    periodicGate);
                    pendingSkillCurator = curator;
                    inner.middleware(
                            new io.agentscope.harness.agent.middleware.SkillCuratorMiddleware(
                                    curator));
                }
            }

            if (!orderedSkillRepos.isEmpty()) {
                io.agentscope.harness.agent.skill.runtime.MarketplaceStager stager =
                        resolvedWorkspace != null
                                ? new io.agentscope.harness.agent.skill.runtime.MarketplaceStager(
                                        resolvedWorkspace)
                                : null;

                boolean shellToolAvailable =
                        !disableShellTool
                                && ToolFilter.isAllowed(ShellExecuteTool.NAME, resolvedToolsConfig);
                ShellPathPolicy shellPolicy =
                        shellToolAvailable
                                ? skillShellPolicy(
                                        filesystem, defaultSandboxContext, resolvedWorkspace)
                                : ShellPathPolicy.noShell();

                HarnessSkillMiddleware skillMiddleware =
                        disableDynamicSkills
                                ? HarnessSkillMiddleware.frozen(
                                        orderedSkillRepos,
                                        agentToolkit,
                                        skillFilter,
                                        visibilityFilter,
                                        stager,
                                        shellPolicy)
                                : new HarnessSkillMiddleware(
                                        orderedSkillRepos,
                                        agentToolkit,
                                        skillFilter,
                                        visibilityFilter,
                                        stager,
                                        shellPolicy);
                skillMiddleware.isolationScope(fsIsolationScope);
                inner.middleware(skillMiddleware);

                // Harness owns both the live and frozen repository paths.
                inner.dynamicSkillsEnabled(false);

                // Wire pre-start staging so sandbox projection picks up .skills-cache content
                // that MarketplaceStager materialises from database-backed repositories. The
                // projection-aware variant also narrows the projected cache subtree to this
                // call's granted skills — residue staged under earlier, wider grants stays on
                // disk but no longer enters the sandbox.
                if (sandboxLifecycleMw != null && stager != null) {
                    sandboxLifecycleMw.setProjectionAwareBeforeStart(
                            skillMiddleware::prestageForProjection);
                }
            } else if (disableDynamicSkills) {
                // No composed repositories exist, but preserve the explicit core opt-out.
                inner.dynamicSkillsEnabled(false);
            }

            // ---- Apply tools.json allow/deny filter ----
            // Platform tools (subagents/teams/tasks/…) survive allow; see ToolFilter.
            if (resolvedToolsConfig != null) {
                ToolFilter.apply(agentToolkit, resolvedToolsConfig);
            }
            captureFrameworkTools(agentToolkit, externalToolNames, frameworkTools);
            // Toolkit copies rebind their own meta tool; Harness must not exclude it.
            if (enableMetaTool) {
                agentToolkit.registerMetaTool();
            }
            Set<String> coreInheritedNames = agentToolkit.getToolNames();

            log.info(
                    "HarnessAgent '{}' built [workspace={}, filesystem={}, subagents={}]",
                    name,
                    resolvedWorkspace,
                    filesystem.getClass().getSimpleName(),
                    localSubagents);

            // ---- Build inner ReActAgent ----
            inner.middleware(new HarnessToolBindings(Collections.unmodifiableMap(frameworkTools)));
            inner.toolkit(agentToolkit);
            ReActAgent delegate = inner.build();
            // Core adds tools during build; finish ownership before exposing the agent.
            captureFrameworkTools(delegate.getToolkit(), coreInheritedNames, frameworkTools);
            frameworkTools
                    .entrySet()
                    .removeIf(
                            entry ->
                                    delegate.getToolkit().getTool(entry.getKey())
                                            != entry.getValue());

            return new HarnessAgent(
                    delegate,
                    resolvedAgentId,
                    wsManager,
                    workspaceFactoryFn,
                    defaultSandboxContext,
                    compactionHook,
                    sandboxLifecycleMw,
                    capabilityResolver,
                    orderedSkillRepos,
                    planModeManager,
                    pendingSkillPromoter,
                    pendingSkillUsageStore,
                    pendingSkillCurator,
                    pendingSkillAuditLog,
                    capturedSubagentMw,
                    distributedStore,
                    pathNormalizer,
                    agentToolkit);
        }
    }

    /** Applies {@code routes} to a builder-resolved primary, keeping its shell when it has one. */
    static AbstractFilesystem withFilesystemRoutes(
            AbstractFilesystem primary, Map<String, AbstractFilesystem> routes) {
        if (primary instanceof AbstractSandboxFilesystem sandbox && !runsOnHostShell(primary)) {
            return new RoutedSandboxFilesystem(sandbox, routes);
        }
        return new CompositeFilesystem(primary, routes);
    }

    /** Shell mode the skill runtime advertises for the backend that serves the workspace. */
    static ShellPathPolicy skillShellPolicy(
            AbstractFilesystem filesystem, SandboxContext sandboxContext, Path workspace) {
        AbstractFilesystem backend = FilesystemUtils.primaryBackend(filesystem);
        if (runsOnHostShell(backend)) {
            return ShellPathPolicy.localWithShell(workspace);
        }
        if (backend instanceof AbstractSandboxFilesystem) {
            String workspacePrefix =
                    sandboxContext != null && sandboxContext.getClientOptions() != null
                            ? sandboxContext.getClientOptions().getWorkspaceRoot()
                            : ShellPathPolicy.SANDBOX_WORKSPACE_PREFIX;
            return ShellPathPolicy.sandbox(workspacePrefix);
        }
        return ShellPathPolicy.noShell();
    }

    /**
     * True when commands run on the host. {@link LocalFilesystemWithShell} also implements
     * {@link AbstractSandboxFilesystem}, so it must not be routed as a sandbox.
     */
    private static boolean runsOnHostShell(AbstractFilesystem filesystem) {
        AbstractFilesystem backend = FilesystemUtils.primaryBackend(filesystem);
        return backend instanceof LocalFilesystemWithShell
                || (backend instanceof OverlayFilesystem overlay
                        && overlay.getUpper() instanceof LocalFilesystemWithShell);
    }
}
