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
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.journal.InvocationRecorder;
import io.agentscope.core.journal.JournalException;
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
import io.agentscope.harness.agent.memory.MemoryFlushManager;
import io.agentscope.harness.agent.memory.compaction.CompactContextTool;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.memory.compaction.ConversationCompactor;
import io.agentscope.harness.agent.memory.compaction.TokenCounterUtil;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.ToLongFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Middleware that performs conversation compaction before each LLM reasoning call.
 *
 * <p>Fires on {@link #onReasoning}. When the compaction threshold is exceeded:
 * <ol>
 *   <li>Long-term memories are flushed from the prefix via {@link MemoryFlushManager}.</li>
 *   <li>The native session log retains the complete conversation before compaction.</li>
 *   <li>The prefix is distilled into a structured summary via one LLM call.</li>
 *   <li>The agent's working {@link AgentState#contextMutable() context} is replaced with
 *       {@code [summaryMsg] + preservedTail}.</li>
 *   <li>The downstream {@link ReasoningInput} is rebuilt with
 *       {@code [systemMsg] + [summaryMsg] + preservedTail}.</li>
 * </ol>
 *
 * <p>When {@link CompactionConfig#getTriggerTokens()} is 0 (dynamic mode, the default), the
 * effective trigger threshold is computed as {@code model.getContextWindowSize() - reserved}.
 * A window learned from a previous overflow error (see {@link LearnedContextWindows}) is used
 * in place of an unreported one; when neither exists, falls back to
 * {@link CompactionConfig#FALLBACK_TRIGGER_TOKENS}.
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
        this.workspaceManager = workspaceManager;
        this.model = model;
        this.config = config;
        this.learnedWindows = learnedWindows;
        this.memoryEnabled = memoryEnabled;
        this.flushPrompt = flushPrompt;
        this.filesystem = filesystem;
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
        int window = windowOf(executionModel);
        int budget =
                window > 0
                        ? Math.max(1, window - config.getReserved())
                        : CompactionConfig.FALLBACK_TRIGGER_TOKENS;
        return prepare(
                        agent,
                        ctx,
                        new ModelCallInput(
                                input.messages(), input.tools(), input.options(), executionModel),
                        budget)
                .flatMapMany(
                        prepared ->
                                next.apply(
                                        new ReasoningInput(
                                                prepared.messages(),
                                                prepared.tools(),
                                                prepared.options())));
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
                                                    filesystem);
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
            if (!frameworkNotice(msg) && userInput(msg)) {
                return history.size() - i;
            }
        }
        return 1;
    }

    /** Background events use an unprefixed marker; other framework messages use the Msg key. */
    private static boolean frameworkNotice(Msg msg) {
        return Boolean.TRUE.equals(msg.getMetadata().get(Msg.METADATA_SYNTHETIC))
                || Boolean.TRUE.equals(msg.getMetadata().get("synthetic"));
    }

    private static boolean userInput(Msg msg) {
        return msg.getRole() == MsgRole.USER
                && !ConversationCompactor.SUMMARY_MSG_NAME.equals(msg.getName());
    }

    /**
     * Describes an approaching compaction for the request that opens a reply, or returns empty
     * when {@link CompactionConfig#getWarningBufferRatio()} is {@code 0}, the reply is already
     * under way, or the conversation is outside the buffer. A conversation that is still at its
     * trigger after preparation could not be reduced, so announcing a later compaction would be
     * wrong.
     *
     * @param history conversation before this preparation, ending with the new input
     * @param tokenCount prepared conversation size, measured like the compaction trigger; read
     *     only when a warning is possible
     * @param conversationMessages prepared conversation message count
     * @param conversationBudget the request's token allowance for the conversation
     */
    public Optional<String> warning(
            List<Msg> history,
            LongSupplier tokenCount,
            int conversationMessages,
            int conversationBudget) {
        if (config.getWarningBufferRatio() == 0 || !opensReply(history)) return Optional.empty();
        long conversationTokens = tokenCount.getAsLong();
        int tokenTrigger = tokenTrigger(conversationBudget);
        int messageTrigger = config.getTriggerMessages();
        boolean countsMessages = messageTrigger > 0;
        if (conversationTokens >= tokenTrigger
                || (countsMessages && conversationMessages >= messageTrigger)) {
            return Optional.empty();
        }
        if (conversationTokens < warningStart(tokenTrigger)
                && !(countsMessages && conversationMessages >= warningStart(messageTrigger))) {
            return Optional.empty();
        }
        return Optional.of(
                "Context usage: about "
                        + conversationTokens
                        + " tokens in "
                        + conversationMessages
                        + " messages. Compaction runs at "
                        + tokenTrigger
                        + " tokens"
                        + (countsMessages ? " or " + messageTrigger + " messages" : "")
                        + " and replaces older messages with a summary.\n"
                        + "If later work depends on exact details from earlier messages, restate"
                        + " them in your reply or save them with an available tool now.\n"
                        + "This is a framework notice, not a user request.");
    }

    /** Tool results and assistant output mean that the reply already started. */
    private static boolean opensReply(List<Msg> history) {
        for (int i = history.size() - 1; i >= 0; i--) {
            if (!frameworkNotice(history.get(i))) return userInput(history.get(i));
        }
        return false;
    }

    private int warningStart(int trigger) {
        return trigger - (int) (trigger * config.getWarningBufferRatio());
    }

    private int tokenTrigger(int conversationBudget) {
        int trigger =
                config.getTriggerTokens() > 0
                        ? Math.min(config.getTriggerTokens(), conversationBudget)
                        : conversationBudget;
        return Math.max(1, trigger);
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
        return Mono.defer(
                () -> {
                    AgentState state = RuntimeContext.resolveAgentState(ctx, agent);
                    List<Msg> original =
                            state == null ? List.of() : List.copyOf(state.contextMutable());
                    return prepareCandidate(agent, ctx, input, conversationBudget, original)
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
        return prepareCandidate(
                agent,
                ctx,
                input,
                conversationBudget,
                canonical,
                TokenCounterUtil::calculateToken,
                message -> TokenCounterUtil.calculateToken(List.of(message)));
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
                    int keep =
                            config.getKeepTokens() >= 0
                                    ? config.getKeepTokens()
                                    : Math.min(
                                            config.getKeepTokensMax(),
                                            Math.max(
                                                    config.getKeepTokensMin(),
                                                    (int)
                                                            (conversationBudget
                                                                    * config
                                                                            .getKeepTokensRatio())));
                    CompactionConfig budgeted =
                            config.withEffective(
                                    tokenTrigger(conversationBudget),
                                    Math.min(keep, Math.max(0, conversationBudget / 2)));
                    Set<String> nonPrunable = nonPrunableToolNames(agent);
                    CompactionConfig effective =
                            nonPrunable.isEmpty()
                                    ? budgeted
                                    : budgeted.withPruneExclusions(nonPrunable);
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
                    ConversationCompactor compactor =
                            new ConversationCompactor(
                                    compactModel,
                                    memoryEnabled
                                            ? new MemoryFlushManager(
                                                    workspaceManager, compactModel, flushPrompt)
                                            : null,
                                    tokenCounter,
                                    toolResultTokenCounter);
                    // Copies may retain message IDs. Only an unchanged view can become durable;
                    // matching IDs alone must not persist hook-edited content or metadata.
                    boolean canCommit = sameSerializedHistory(canonical, conversation);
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
                                                            agent.getName(),
                                                            rc.getSessionId() == null
                                                                    ? "default"
                                                                    : rc.getSessionId(),
                                                            batch)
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
