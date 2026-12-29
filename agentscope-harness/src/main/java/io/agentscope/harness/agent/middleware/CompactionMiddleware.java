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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.ThreadKey;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.journal.InvocationRecorder;
import io.agentscope.core.journal.JournalException;
import io.agentscope.core.journal.ThreadHistory;
import io.agentscope.core.journal.ThreadJournalStore;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.util.ExceptionUtils;
import io.agentscope.core.util.JsonException;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.harness.agent.context.LearnedContextWindows;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.journal.WorkspaceThreadJournalStore;
import io.agentscope.harness.agent.memory.MemoryFlushManager;
import io.agentscope.harness.agent.memory.compaction.CompactContextTool;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.memory.compaction.ConversationCompactor;
import io.agentscope.harness.agent.memory.compaction.TokenCounterUtil;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.ToLongFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

/**
 * Middleware that performs conversation compaction before each LLM reasoning call.
 *
 * <p>Fires on {@link #onReasoning}. When the compaction threshold is exceeded:
 * <ol>
 *   <li>Long-term memories are flushed from the prefix via {@link MemoryFlushManager}.</li>
 *   <li>The native session log retains the complete conversation before compaction.</li>
 *   <li>The prefix is distilled into a structured summary.</li>
 *   <li>The agent's working {@link AgentState#contextMutable() context} is replaced with
 *       {@code [summaryMsg] + preservedTail}.</li>
 *   <li>The downstream {@link ReasoningInput} is rebuilt with
 *       {@code [systemMsg] + [summaryMsg] + preservedTail}.</li>
 * </ol>
 *
 * <p>When {@link CompactionConfig#getTriggerTokens()} is 0 (dynamic mode, the default), the
 * effective trigger scales the final request compiler's model window or input cap by {@link
 * CompactionConfig#getTriggerRatio()} (default {@value CompactionConfig#DEFAULT_TRIGGER_RATIO}).
 * Standalone middleware scales the budget from {@link CompactionConfig#standaloneBudget(int)}.
 * A window learned from a previous overflow error (see {@link LearnedContextWindows}) is used
 * in place of an unreported one. Without either, standalone compaction uses
 * {@link CompactionConfig#FALLBACK_TRIGGER_TOKENS} as its budget before applying the ratio.
 */
public class CompactionMiddleware implements HarnessRuntimeMiddleware {

    private static final Logger log = LoggerFactory.getLogger(CompactionMiddleware.class);

    /**
     * Reads serialized histories as exact decimal trees: restored copies keep their values
     * across Integer/Double/BigDecimal coercion, while edits to decimal metadata beyond
     * double precision still compare unequal. Numbers compare by exact value only, so
     * scale-only and notation-only changes ("1.10" vs "1.1", "1e2" vs "100") count as
     * unchanged.
     */
    private static final ObjectReader HISTORY_VALUES =
            new ObjectMapper().reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    private final WorkspaceManager workspaceManager;
    private final Model model;
    private final CompactionConfig config;
    private final LearnedContextWindows learnedWindows;
    private final boolean memoryEnabled;
    private final String flushPrompt;
    private final AbstractFilesystem filesystem;
    private final ThreadJournalStore recoveryJournal;
    private final String journalAgentId;

    public CompactionMiddleware(
            WorkspaceManager workspaceManager, Model model, CompactionConfig config) {
        this(workspaceManager, model, config, null);
    }

    public CompactionMiddleware(
            WorkspaceManager workspaceManager,
            Model model,
            CompactionConfig config,
            LearnedContextWindows learnedWindows) {
        this(workspaceManager, model, config, learnedWindows, true);
    }

    /** Allows Harness to gate memory extraction independently of conversation compaction. */
    public CompactionMiddleware(
            WorkspaceManager workspaceManager,
            Model model,
            CompactionConfig config,
            LearnedContextWindows learnedWindows,
            boolean memoryEnabled) {
        this(workspaceManager, model, config, learnedWindows, memoryEnabled, null);
    }

    /**
     * @param flushPrompt system prompt for pre-compaction memory extraction; {@code null} uses
     *     {@link MemoryFlushManager#DEFAULT_FLUSH_PROMPT}
     */
    public CompactionMiddleware(
            WorkspaceManager workspaceManager,
            Model model,
            CompactionConfig config,
            LearnedContextWindows learnedWindows,
            boolean memoryEnabled,
            String flushPrompt) {
        this(workspaceManager, model, config, learnedWindows, memoryEnabled, flushPrompt, null);
    }

    /**
     * @param filesystem scoped workspace filesystem for image offload; {@code null} uses
     *     pathless removal notices
     */
    public CompactionMiddleware(
            WorkspaceManager workspaceManager,
            Model model,
            CompactionConfig config,
            LearnedContextWindows learnedWindows,
            boolean memoryEnabled,
            String flushPrompt,
            AbstractFilesystem filesystem) {
        this(
                workspaceManager,
                model,
                config,
                learnedWindows,
                memoryEnabled,
                flushPrompt,
                filesystem,
                null,
                null);
    }

    /** 使用与历史工具相同的日志和工作区，在截断前核验消息。 */
    public CompactionMiddleware(
            WorkspaceManager workspaceManager,
            Model model,
            CompactionConfig config,
            LearnedContextWindows learnedWindows,
            boolean memoryEnabled,
            String flushPrompt,
            AbstractFilesystem filesystem,
            ThreadJournalStore recoveryJournal,
            String journalAgentId) {
        this.workspaceManager = workspaceManager;
        this.model = model;
        this.config = config;
        this.learnedWindows = learnedWindows;
        this.memoryEnabled = memoryEnabled;
        this.flushPrompt = flushPrompt;
        this.filesystem = filesystem;
        this.recoveryJournal = recoveryJournal;
        this.journalAgentId = journalAgentId;
    }

    /** Narrow declaration: subclasses overriding more hooks must extend this set. */
    @Override
    public Set<ExtensionPoint> activePoints() {
        return EnumSet.of(ExtensionPoint.ON_REASONING);
    }

    @Override
    public Flux<AgentEvent> onReasoning(
            Agent agent,
            RuntimeContext ctx,
            ReasoningInput input,
            Function<ReasoningInput, Flux<AgentEvent>> next) {
        Model executionModel = effectiveModel(agent, ctx);
        int budget = config.standaloneBudget(windowOf(executionModel));
        return Flux.defer(
                () -> {
                    Sinks.Many<AgentEvent> compactionEvents =
                            Sinks.many().unicast().onBackpressureBuffer();
                    return prepare(
                                    agent,
                                    ctx,
                                    new ModelCallInput(
                                            input.messages(),
                                            input.tools(),
                                            input.options(),
                                            executionModel),
                                    budget,
                                    compactionEvents::tryEmitNext)
                            .flatMapMany(
                                    prepared -> {
                                        compactionEvents.tryEmitComplete();
                                        return Flux.concat(
                                                compactionEvents.asFlux(),
                                                next.apply(
                                                        new ReasoningInput(
                                                                prepared.messages(),
                                                                prepared.tools(),
                                                                prepared.options())));
                                    });
                });
    }

    /**
     * Resolves the model that will actually process this conversation, so the trigger budget is
     * derived from the effective model's context window: a dedicated {@link
     * CompactionConfig#getModel()} when configured, else the executing {@link ReActAgent}'s
     * per-call model (the {@link RuntimeContext} model id when set, else the build-time
     * instance or string reference — {@link ReActAgent#getModel(RuntimeContext)} handles both).
     * Wiring guarantees one of the two exists.
     */
    private Model effectiveModel(Agent agent, RuntimeContext ctx) {
        if (model != null) {
            return model;
        }
        if (agent instanceof ReActAgent react) {
            return react.getModel(ctx);
        }
        return null;
    }

    /** Declared window when available, else one learned from a previous overflow. */
    private int windowOf(Model executionModel) {
        return executionModel == null
                ? 0
                : learnedWindows != null
                        ? learnedWindows.effectiveWindow(executionModel)
                        : executionModel.getContextWindowSize();
    }

    /** Learning must never turn a recoverable overflow into a different failure. */
    private void learnOverflowWindow(Model overflowed, Throwable error) {
        if (learnedWindows == null || overflowed == null) {
            return;
        }
        try {
            learnedWindows.recordOverflow(overflowed, error);
        } catch (RuntimeException e) {
            log.debug("Could not learn the context window from the overflow error", e);
        }
    }

    /** Retry provider context overflow within the same reasoning step. */
    public HarnessRuntimeMiddleware overflowRecovery() {
        return new HarnessRuntimeMiddleware() {
            @Override
            public Set<ExtensionPoint> activePoints() {
                return EnumSet.of(ExtensionPoint.ON_REASONING);
            }

            @Override
            public Flux<AgentEvent> onReasoning(
                    Agent agent,
                    RuntimeContext ctx,
                    ReasoningInput input,
                    Function<ReasoningInput, Flux<AgentEvent>> next) {
                if (!(agent instanceof ReActAgent react)) return next.apply(input);
                AgentState initialState = RuntimeContext.resolveAgentState(ctx, agent);
                List<Msg> initialHistory =
                        initialState == null ? List.of() : List.copyOf(initialState.getContext());
                return next.apply(input)
                        .onErrorResume(
                                error -> {
                                    if (ExceptionUtils.containsInterruptedException(error)
                                            || JournalException.causedBy(error)
                                            || !isContextOverflowError(error))
                                        return Flux.error(error);
                                    // Per-call resolution (ctx-aware) so a string-reference agent
                                    // works here too.
                                    Model overflowed = react.getModel(ctx);
                                    learnOverflowWindow(overflowed, error);
                                    AgentState state = RuntimeContext.resolveAgentState(ctx, agent);
                                    if (state == null || state.getContext().isEmpty())
                                        return Flux.error(error);
                                    List<Msg> before = List.copyOf(state.getContext());
                                    // The final request preparer may already have compacted state
                                    // before the provider rejected the request. Retry from that
                                    // latest history.
                                    var retryMessages = new ArrayList<Msg>();
                                    input.messages().stream()
                                            .filter(
                                                    message ->
                                                            message.getRole() == MsgRole.SYSTEM
                                                                    || (message.isRequestProjection(
                                                                                    initialHistory)
                                                                            && message
                                                                                    .isRequestProjection(
                                                                                            before)))
                                            .forEach(retryMessages::add);
                                    retryMessages.addAll(before);
                                    var forced =
                                            new CompactionMiddleware(
                                                    workspaceManager,
                                                    model,
                                                    CompactionConfig.builder()
                                                            .triggerMessages(1)
                                                            .keepMessages(recoveryTailSize(before))
                                                            .keepTokens(0)
                                                            .maxImages(config.getMaxImages())
                                                            .flushBeforeCompact(
                                                                    config.isFlushBeforeCompact())
                                                            .build(),
                                                    learnedWindows,
                                                    memoryEnabled,
                                                    flushPrompt,
                                                    filesystem,
                                                    recoveryJournal,
                                                    journalAgentId);
                                    return forced.prepareCandidate(
                                                    agent,
                                                    ctx,
                                                    new ModelCallInput(
                                                            retryMessages,
                                                            input.tools(),
                                                            input.options(),
                                                            // Per-call resolution (ctx-aware) so a
                                                            // string-reference agent works here
                                                            // too.
                                                            overflowed),
                                                    CompactionConfig.FALLBACK_TRIGGER_TOKENS,
                                                    before)
                                            .flatMapMany(
                                                    candidate -> {
                                                        if (candidate.history().equals(before)
                                                                || !state.getContext()
                                                                        .equals(before))
                                                            return Flux.error(error);
                                                        applyToContext(state, candidate.history());
                                                        // next creates a new model call; the turn,
                                                        // execution and writer stay unchanged.
                                                        return next.apply(
                                                                new ReasoningInput(
                                                                        candidate
                                                                                .input()
                                                                                .messages(),
                                                                        candidate.input().tools(),
                                                                        candidate
                                                                                .input()
                                                                                .options()));
                                                    });
                                });
            }
        };
    }

    private int recoveryTailSize(List<Msg> history) {
        // Keep the current user input with its tool results if it is still within the recent
        // message window and there is an older prefix to compact.
        int first = Math.max(1, history.size() - config.getKeepMessages());
        for (int i = history.size() - 1; i >= first; i--) {
            Msg msg = history.get(i);
            if (msg.getRole() == MsgRole.USER
                    && !Boolean.TRUE.equals(msg.getMetadata().get(Msg.METADATA_SYNTHETIC))
                    && !Boolean.TRUE.equals(msg.getMetadata().get("synthetic"))
                    && !ConversationCompactor.SUMMARY_MSG_NAME.equals(msg.getName())) {
                return history.size() - i;
            }
        }
        return 1;
    }

    public static boolean isContextOverflowError(Throwable error) {
        String message = error.getMessage();
        if (message == null) return false;
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("context_length_exceeded")
                || lower.contains("context length")
                || lower.contains("maximum context")
                || lower.contains("token limit")
                || lower.contains("too many tokens")
                || lower.contains("exceeds the model's maximum")
                || lower.contains("reduce the length");
    }

    /** Compact at the final model boundary, using the actual request's conversation allowance. */
    public Mono<ModelCallInput> prepare(
            Agent agent, RuntimeContext ctx, ModelCallInput input, int conversationBudget) {
        return prepare(agent, ctx, input, conversationBudget, null);
    }

    /**
     * Same as {@link #prepare(Agent, RuntimeContext, ModelCallInput, int)}, additionally
     * forwarding compaction lifecycle events ({@code COMPACTION_START} /
     * {@code COMPACTION_END}) to {@code compactionEvents} when compaction actually runs.
     */
    public Mono<ModelCallInput> prepare(
            Agent agent,
            RuntimeContext ctx,
            ModelCallInput input,
            int conversationBudget,
            Consumer<AgentEvent> compactionEvents) {
        return Mono.defer(
                () -> {
                    AgentState state = RuntimeContext.resolveAgentState(ctx, agent);
                    List<Msg> original =
                            state == null ? List.of() : List.copyOf(state.contextMutable());
                    return prepareCandidate(
                                    agent,
                                    ctx,
                                    input,
                                    conversationBudget,
                                    original,
                                    compactionEvents)
                            .map(
                                    candidate -> {
                                        if (state != null
                                                && state.contextMutable().equals(original)) {
                                            applyToContext(state, candidate.history());
                                        }
                                        return candidate.input();
                                    });
                });
    }

    /** A model view and candidate durable history. Creating it never replaces active history. */
    public record Candidate(ModelCallInput input, List<Msg> history) {
        public Candidate {
            history = List.copyOf(history);
        }
    }

    public Mono<Candidate> prepareCandidate(
            Agent agent,
            RuntimeContext ctx,
            ModelCallInput input,
            int conversationBudget,
            List<Msg> canonical) {
        ToLongFunction<Msg> messageTokens =
                message -> TokenCounterUtil.calculateToken(List.of(message));
        return prepareCandidate(
                agent,
                ctx,
                input,
                conversationBudget,
                canonical,
                ConversationCompactor.withTailLowerBound(
                        TokenCounterUtil::calculateToken, messageTokens, 0),
                messageTokens);
    }

    /** Same as the five-argument form, forwarding compaction lifecycle events. */
    public Mono<Candidate> prepareCandidate(
            Agent agent,
            RuntimeContext ctx,
            ModelCallInput input,
            int conversationBudget,
            List<Msg> canonical,
            Consumer<AgentEvent> compactionEvents) {
        ToLongFunction<Msg> messageTokens =
                message -> TokenCounterUtil.calculateToken(List.of(message));
        return prepareCandidate(
                agent,
                ctx,
                input,
                conversationBudget,
                canonical,
                ConversationCompactor.withTailLowerBound(
                        TokenCounterUtil::calculateToken, messageTokens, 0),
                messageTokens,
                compactionEvents);
    }

    /**
     * Prepares a candidate using the final request compiler's conversation token counter.
     * The counter excludes fixed inputs already deducted from {@code conversationBudget}.
     * The separate tool-result counter prices one result without unrelated projections or
     * fixed request overhead, using the same estimation rules.
     */
    public Mono<Candidate> prepareCandidate(
            Agent agent,
            RuntimeContext ctx,
            ModelCallInput input,
            int conversationBudget,
            List<Msg> canonical,
            ToLongFunction<List<Msg>> tokenCounter,
            ToLongFunction<Msg> toolResultTokenCounter) {
        return prepareCandidate(
                agent,
                ctx,
                input,
                conversationBudget,
                canonical,
                tokenCounter,
                toolResultTokenCounter,
                null);
    }

    /**
     * Same as {@link #prepareCandidate(Agent, RuntimeContext, ModelCallInput, int, List,
     * ToLongFunction, ToLongFunction)}, additionally forwarding compaction lifecycle events
     * ({@code COMPACTION_START} / {@code COMPACTION_END}) to {@code compactionEvents} when
     * compaction actually runs.
     */
    public Mono<Candidate> prepareCandidate(
            Agent agent,
            RuntimeContext ctx,
            ModelCallInput input,
            int conversationBudget,
            List<Msg> canonical,
            ToLongFunction<List<Msg>> tokenCounter,
            ToLongFunction<Msg> toolResultTokenCounter,
            Consumer<AgentEvent> compactionEvents) {
        return prepareRequestCandidate(
                agent,
                ctx,
                input,
                conversationBudget,
                conversationBudget,
                0,
                canonical,
                tokenCounter,
                toolResultTokenCounter,
                compactionEvents);
    }

    /** Prepares a final request with the full-input watermark and the available history budget. */
    public Mono<Candidate> prepareRequestCandidate(
            Agent agent,
            RuntimeContext ctx,
            ModelCallInput input,
            int conversationBudget,
            int ratioBudget,
            long fixedTokens,
            List<Msg> canonical,
            ToLongFunction<List<Msg>> tokenCounter,
            ToLongFunction<Msg> toolResultTokenCounter) {
        return prepareRequestCandidate(
                agent,
                ctx,
                input,
                conversationBudget,
                ratioBudget,
                fixedTokens,
                canonical,
                tokenCounter,
                toolResultTokenCounter,
                null);
    }

    /**
     * Same as {@link #prepareRequestCandidate(Agent, RuntimeContext, ModelCallInput, int, int,
     * long, List, ToLongFunction, ToLongFunction)}, additionally forwarding compaction lifecycle
     * events to {@code compactionEvents} when compaction actually runs.
     */
    public Mono<Candidate> prepareRequestCandidate(
            Agent agent,
            RuntimeContext ctx,
            ModelCallInput input,
            int conversationBudget,
            int ratioBudget,
            long fixedTokens,
            List<Msg> canonical,
            ToLongFunction<List<Msg>> tokenCounter,
            ToLongFunction<Msg> toolResultTokenCounter,
            Consumer<AgentEvent> compactionEvents) {
        return Mono.defer(
                () -> {
                    RuntimeContext rc = ctx == null ? RuntimeContext.empty() : ctx;
                    List<Msg> prefix = new ArrayList<>();
                    List<Msg> conversation = new ArrayList<>();
                    for (Msg msg : input.messages()) {
                        if (msg.getRole() == MsgRole.SYSTEM || msg.isRequestProjection(canonical)) {
                            prefix.add(msg);
                        } else {
                            conversation.add(msg);
                        }
                    }
                    CompactionConfig budgeted =
                            config.resolveForRequestBudget(
                                    conversationBudget, ratioBudget, fixedTokens);
                    CompactionConfig effective =
                            budgeted.getPruneConfig() == null
                                    ? budgeted
                                    : budgeted.withPruneExclusions(nonPrunableToolNames(agent));
                    // Dedicated compaction model when configured; otherwise the executing
                    // agent's per-call model (context pin or identity resolution, else its
                    // default), so the summary follows the model serving the conversation.
                    Model compactModel = model;
                    if (compactModel == null && agent instanceof ReActAgent react) {
                        compactModel = react.getModel(rc);
                    }
                    if (compactModel == null) {
                        compactModel = input.model();
                    }
                    // Copies with matching message IDs may still have been rewritten by hooks;
                    // persist only an unchanged view.
                    boolean canCommit = sameSerializedHistory(canonical, conversation);
                    ThreadKey journalKey = resolveThreadKey(agent, rc);
                    ConversationCompactor compactor =
                            new ConversationCompactor(
                                    compactModel,
                                    memoryEnabled
                                            ? new MemoryFlushManager(
                                                    workspaceManager, compactModel, flushPrompt)
                                            : null,
                                    tokenCounter,
                                    toolResultTokenCounter,
                                    canCommit && recoveryJournal != null
                                            ? prefixToRemove ->
                                                    ensureReadableHistory(
                                                            agent,
                                                            rc,
                                                            journalKey,
                                                            canonical,
                                                            prefixToRemove)
                                            : null);
                    String historyAgentId =
                            journalKey != null
                                    ? journalKey.agentId()
                                    : journalAgentId != null
                                            ? journalAgentId
                                            : agent == null ? null : agent.getName();
                    String historySessionId =
                            journalKey != null
                                    ? journalKey.sessionId()
                                    : rc.getSessionId() != null && !rc.getSessionId().isBlank()
                                            ? rc.getSessionId()
                                            : "default";
                    var batch =
                            effective.isCompactContextEnabled()
                                    ? CompactContextTool.currentBatch(canonical, canCommit)
                                    : CompactContextTool.Batch.NONE;
                    // With no auxiliary model call, the first before_model checkpoint would
                    // otherwise record only the settled receipt. Stage the real tool results first.
                    if (batch != CompactContextTool.Batch.NONE) {
                        var recorder = InvocationRecorder.from(rc);
                        if (recorder != null) {
                            AgentState state = RuntimeContext.resolveAgentState(rc, agent);
                            if (state != null)
                                recorder.captureState(state, "before_compact_context");
                        }
                    }
                    // On a divergent request, only the matched receipt may change in history.
                    List<Msg> view = batch.failProjectedIfUncommittable(conversation);
                    List<Msg> durable = batch.failIfUncommittable(canonical);
                    // Cap before the shared compactor decides what to preserve or summarize.
                    return ContextImageOffloader.cap(view, effective.getMaxImages(), filesystem, rc)
                            .flatMap(
                                    retained ->
                                            compactor
                                                    .compactIfNeeded(
                                                            rc,
                                                            retained,
                                                            effective,
                                                            historyAgentId,
                                                            historySessionId,
                                                            batch,
                                                            compactionEvents)
                                                    .onErrorResume(
                                                            error -> {
                                                                if (ExceptionUtils
                                                                                .containsInterruptedException(
                                                                                        error)
                                                                        || JournalException
                                                                                .causedBy(error))
                                                                    return Mono.error(error);
                                                                log.warn(
                                                                        "Compaction failed; final"
                                                                            + " request budget"
                                                                            + " validation still"
                                                                            + " applies",
                                                                        error);
                                                                return Mono.just(Optional.empty());
                                                            })
                                                    .map(
                                                            result -> {
                                                                if (result.isEmpty()
                                                                        && retained == conversation)
                                                                    return new Candidate(
                                                                            input, canonical);
                                                                List<Msg> compacted =
                                                                        result.orElse(retained);
                                                                List<Msg> messages =
                                                                        new ArrayList<>(prefix);
                                                                messages.addAll(compacted);
                                                                return new Candidate(
                                                                        new ModelCallInput(
                                                                                List.copyOf(
                                                                                        messages),
                                                                                input.tools(),
                                                                                input.options(),
                                                                                input.model()),
                                                                        canCommit
                                                                                ? compacted
                                                                                : durable);
                                                            }));
                });
    }

    private ThreadKey resolveThreadKey(Agent agent, RuntimeContext rc) {
        if (agent instanceof ReActAgent react) {
            ThreadKey key = react.threadKey(rc);
            if (key != null) {
                return key;
            }
        }
        String resolvedAgent =
                journalAgentId != null && !journalAgentId.isBlank()
                        ? journalAgentId
                        : agent == null ? null : agent.getName();
        String resolvedSession = rc.getSessionId();
        String resolvedThread = rc.getThreadId();
        if (resolvedAgent == null
                || resolvedAgent.isBlank()
                || resolvedSession == null
                || resolvedSession.isBlank()
                || resolvedThread == null
                || resolvedThread.isBlank()) {
            return null;
        }
        return new ThreadKey(rc.getUserId(), resolvedAgent, resolvedSession, resolvedThread);
    }

    private Mono<Boolean> ensureReadableHistory(
            Agent agent,
            RuntimeContext rc,
            ThreadKey key,
            List<Msg> canonical,
            List<Msg> prefixToRemove) {
        InvocationRecorder recorder = InvocationRecorder.from(rc);
        if (recorder == null || key == null) {
            return Mono.just(false);
        }
        // 图片卸载、参数截短和工具裁剪可保留 ID。核验原文，不能拿处理后的预览代替原件。
        Set<String> removedIds = new HashSet<>();
        for (Msg message : prefixToRemove) {
            if (!removedIds.add(message.getId())) return Mono.just(false);
        }
        List<Msg> originals =
                canonical.stream().filter(msg -> removedIds.contains(msg.getId())).toList();
        if (originals.size() != prefixToRemove.size()) return Mono.just(false);
        Mono<Boolean> archived =
                Mono.fromCallable(
                                () -> {
                                    var journal =
                                            WorkspaceThreadJournalStore.openForHistory(
                                                    recoveryJournal, key, rc);
                                    var byId = new HashMap<String, Msg>();
                                    for (Msg msg : ThreadHistory.transcript(journal).messages()) {
                                        if (removedIds.contains(msg.getId()))
                                            byId.put(msg.getId(), msg);
                                    }
                                    if (byId.size() != originals.size()) return false;
                                    return sameSerializedHistory(
                                            originals,
                                            originals.stream()
                                                    .map(msg -> byId.get(msg.getId()))
                                                    .toList());
                                })
                        .subscribeOn(Schedulers.boundedElastic());
        return archived.flatMap(
                found -> {
                    if (found) return Mono.just(true);
                    AgentState state = rc.getAgentState();
                    if (state == null) {
                        state =
                                agent instanceof ReActAgent react
                                        ? react.getAgentState(rc)
                                        : RuntimeContext.resolveAgentState(rc, agent);
                        if (state == null
                                || !sameSerializedHistory(canonical, state.getContext())) {
                            return Mono.just(false);
                        }
                    }
                    return recorder.checkpoint(state, "before_compaction_truncation")
                            .then(archived);
                });
    }

    /** Names of tools in {@code toolkit} that declare themselves non-prunable. */
    public static Set<String> nonPrunableToolNames(Toolkit toolkit) {
        if (toolkit == null) {
            return Set.of();
        }
        Set<String> names = new HashSet<>();
        for (String name : toolkit.getToolNames()) {
            AgentTool tool = toolkit.getTool(name);
            if (tool != null && !tool.isPrunable()) {
                names.add(name);
            }
        }
        return names;
    }

    private static Set<String> nonPrunableToolNames(Agent agent) {
        return nonPrunableToolNames(agent.getToolkit());
    }

    private static boolean sameSerializedHistory(List<Msg> canonical, List<Msg> conversation) {
        if (canonical.equals(conversation)) return true;
        if (canonical.size() != conversation.size()) return false;
        var codec = JsonUtils.getJsonCodec();
        try {
            // Normalize restored number types without rounding distinct decimal metadata values.
            return HISTORY_VALUES
                    .readTree(codec.toJson(canonical))
                    .equals(HISTORY_VALUES.readTree(codec.toJson(conversation)));
        } catch (JsonException | JsonProcessingException error) {
            // A history that cannot be serialized or parsed cannot be proven unchanged; skip
            // the writeback instead of failing the reasoning call.
            return false;
        }
    }

    private static void applyToContext(AgentState state, List<Msg> compacted) {
        if (state == null) {
            log.warn("Cannot apply compacted messages: AgentState is null");
            return;
        }
        try {
            List<Msg> ctx = state.contextMutable();
            ctx.clear();
            ctx.addAll(compacted);
            log.debug("Applied compacted messages to state ({} messages)", compacted.size());
        } catch (Exception e) {
            log.warn("Failed to apply compacted messages to state: {}", e.getMessage());
        }
    }
}
