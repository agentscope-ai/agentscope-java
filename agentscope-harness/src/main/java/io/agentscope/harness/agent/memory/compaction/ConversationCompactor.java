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
package io.agentscope.harness.agent.memory.compaction;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEventEmitter;
import io.agentscope.core.event.CustomEvent;
import io.agentscope.core.formatter.DocumentReferenceRenderer;
import io.agentscope.core.journal.InvocationRecorder;
import io.agentscope.core.journal.JournalException;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.FinishReasons;
import io.agentscope.core.model.Model;
import io.agentscope.core.util.ExceptionUtils;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.harness.agent.context.ContextBudgetExceededException;
import io.agentscope.harness.agent.context.ContextModelCalls;
import io.agentscope.harness.agent.context.MessageDates;
import io.agentscope.harness.agent.memory.MemoryFlushManager;
import io.agentscope.harness.agent.memory.compaction.CompactContextTool.Batch;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig.TruncateArgsConfig;
import io.agentscope.harness.agent.middleware.CompactionMiddleware;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.ToLongFunction;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Exceptions;
import reactor.core.publisher.Mono;

/**
 * <h2>Algorithm</h2>
 * <ol>
 *   <li><b>Check trigger</b> — token count or message count exceeds threshold</li>
 *   <li><b>Determine cutoff</b> — choose a recent tail by the "keep" budget, preserve tool-call
 *       pairs, and carry the latest user input forward verbatim.</li>
 *   <li><b>Memory flush</b> (optional) — extract long-term memories from the prefix via
 *       {@link MemoryFlushManager#flushMemories}</li>
 *   <li><b>Summarize</b> — distill the prefix into a structured summary, in batches when needed</li>
 *   <li><b>Rebuild</b> — return {@code [summaryUserMsg] + preservedTail}</li>
 * </ol>
 *
 * <p>The caller is responsible for updating both the agent's working memory and the LLM-facing
 * message list (see {@link CompactionMiddleware}).
 */
public class ConversationCompactor {

    private static final Logger log = LoggerFactory.getLogger(ConversationCompactor.class);

    /** Marker stored in message name to identify injected summary messages. */
    public static final String SUMMARY_MSG_NAME = "__compaction_summary__";

    /**
     * Boolean metadata flag for synthetic messages that must not be sent to the compaction
     * summary or memory-flush model. The message remains eligible for normal reasoning.
     */
    public static final String EXCLUDE_FROM_MODEL_INPUT_METADATA_KEY =
            "agentscope.compaction.exclude_from_model_input";

    /**
     * {@link CustomEvent#getName()} emitted when a compaction starts its LLM-backed work. The
     * value carries {@code compactionId}, {@code beforeMsgCount} and {@code beforeTokenCount}.
     * Stream-only: the name must match the
     * {@link io.agentscope.core.journal.InvocationRecorder#observe} mapping that skips journaling.
     */
    public static final String COMPACTION_STARTED_EVENT = "context_compaction_started";

    /**
     * {@link CustomEvent#getName()} emitted when a compaction ends. The value adds {@code
     * status} ({@code completed}, {@code failed} or {@code cancelled}) to the started fields; a
     * completed compaction also carries {@code afterMsgCount} and {@code afterTokenCount}.
     */
    public static final String COMPACTION_FINISHED_EVENT = "context_compaction_finished";

    /** Metadata marker preventing an existing preview from being pruned again. */
    static final String TOOL_RESULT_PRUNED_METADATA_KEY =
            "agentscope.compaction.tool_result_pruned";

    /** Metadata marker preventing already-truncated tool arguments from being rewritten again. */
    static final String TOOL_ARGS_TRUNCATED_METADATA_KEY = "agentscope.tool_args_truncated";

    /**
     * Metadata key recording the ID of the latest genuine user message when it was kept in the
     * summarization input for provenance while simultaneously carried verbatim into the tail.
     */
    static final String CARRIED_LATEST_USER_ID_METADATA_KEY = "context.carried_latest_user_id";

    private final Model model;
    private final MemoryFlushManager flushManager;
    private final ToLongFunction<List<Msg>> tokenCounter;
    private final ToLongFunction<Msg> toolResultTokenCounter;
    private final Function<List<Msg>, Mono<Boolean>> archivedHistory;
    private final AgentEventEmitter events;

    public ConversationCompactor(Model model, MemoryFlushManager flushManager) {
        this(
                model,
                flushManager,
                withTailLowerBound(
                        TokenCounterUtil::calculateToken,
                        message -> TokenCounterUtil.calculateToken(List.of(message)),
                        0),
                message -> TokenCounterUtil.calculateToken(List.of(message)));
    }

    /**
     * Uses the caller's counters with the same estimation rules but distinct counting scopes.
     *
     * @param tokenCounter nonnegative candidate conversation cost for triggers, retention and
     *                     metrics; excludes already-budgeted fixed inputs and may include
     *                     dynamic projections, so it need not be additive or monotonic
     * @param toolResultTokenCounter nonnegative cost of one tool-result message for pruning;
     *                               excludes unrelated projections and fixed request overhead
     */
    public ConversationCompactor(
            Model model,
            MemoryFlushManager flushManager,
            ToLongFunction<List<Msg>> tokenCounter,
            ToLongFunction<Msg> toolResultTokenCounter) {
        this(model, flushManager, tokenCounter, toolResultTokenCounter, null);
    }

    /** Enables truncation fallback when the removed history can be read from the session log. */
    public ConversationCompactor(
            Model model,
            MemoryFlushManager flushManager,
            ToLongFunction<List<Msg>> tokenCounter,
            ToLongFunction<Msg> toolResultTokenCounter,
            Function<List<Msg>, Mono<Boolean>> archivedHistory) {
        this(model, flushManager, tokenCounter, toolResultTokenCounter, archivedHistory, null);
    }

    /**
     * Also reports each compaction to {@code events} as {@link #COMPACTION_STARTED_EVENT} and
     * {@link #COMPACTION_FINISHED_EVENT}, independent of the thread journal.
     *
     * @param events receives lifecycle events; {@code null} disables reporting
     */
    public ConversationCompactor(
            Model model,
            MemoryFlushManager flushManager,
            ToLongFunction<List<Msg>> tokenCounter,
            ToLongFunction<Msg> toolResultTokenCounter,
            Function<List<Msg>, Mono<Boolean>> archivedHistory,
            AgentEventEmitter events) {
        this.model = model;
        this.flushManager = flushManager;
        this.tokenCounter = tokenCounter;
        this.toolResultTokenCounter = toolResultTokenCounter;
        this.archivedHistory = archivedHistory;
        this.events = events;
    }

    // -------------------------------------------------------------------------
    // Public API
    // -------------------------------------------------------------------------

    /**
     * Runs compaction on the supplied conversation messages if a trigger condition is met.
     *
     * <p>Only <em>conversation</em> messages (non-SYSTEM) should be passed. The caller must
     * separate system messages before invoking this method and re-prepend them after.
     *
     * @param conversationMessages non-SYSTEM messages (USER / ASSISTANT / TOOL)
     * @param config               compaction configuration; a dynamic trigger is resolved against
     *                             the standalone budget when the caller has not resolved it
     * @param agentId              agent identifier used for the session history reference
     * @param sessionId            session identifier used for the session history reference
     * @return {@code Optional.empty()} when the conversation is unchanged; otherwise a
     *         replacement message list. The replacement contains lightweight reductions when
     *         summarization is skipped, or {@code [summaryUserMsg] + preservedTail} after
     *         summarization.
     */
    public Mono<Optional<List<Msg>>> compactIfNeeded(
            RuntimeContext rc,
            List<Msg> conversationMessages,
            CompactionConfig config,
            String agentId,
            String sessionId) {
        return compactIfNeeded(rc, conversationMessages, config, agentId, sessionId, Batch.NONE);
    }

    /** Use the buffered token threshold only for a committable batch. Automatic compaction still protects the current exchange on a request-only view. */
    public Mono<Optional<List<Msg>>> compactIfNeeded(
            RuntimeContext rc,
            List<Msg> conversationMessages,
            CompactionConfig config,
            String agentId,
            String sessionId,
            Batch batch) {
        CompactionConfig effective =
                config.resolveForStandalone(model == null ? 0 : model.getContextWindowSize());
        if (!batch.proactive) {
            return compactRecorded(rc, conversationMessages, effective, agentId, sessionId, batch);
        }
        return Mono.defer(
                        () ->
                                compactRecorded(
                                        rc,
                                        conversationMessages,
                                        effective,
                                        agentId,
                                        sessionId,
                                        batch))
                .onErrorResume(
                        error -> {
                            if (ExceptionUtils.containsInterruptedException(error)
                                    || JournalException.causedBy(error)) return Mono.error(error);
                            log.warn("Requested compaction failed", error);
                            return Mono.just(
                                    Optional.of(batch.finish(conversationMessages, "failed")));
                        });
    }

    private Mono<Optional<List<Msg>>> compactRecorded(
            RuntimeContext rc,
            List<Msg> conversationMessages,
            CompactionConfig config,
            String agentId,
            String sessionId,
            Batch batch) {
        var recorder = InvocationRecorder.from(rc);
        int beforeMsgCount = conversationMessages == null ? 0 : conversationMessages.size();
        long beforeTokenCount = tokenCounter.applyAsLong(conversationMessages);
        boolean triggered =
                conversationMessages != null
                        && !conversationMessages.isEmpty()
                        && shouldCompact(
                                conversationMessages, beforeTokenCount, config, batch.proactive);
        if ((recorder == null && events == null) || !triggered)
            return compactCandidate(rc, conversationMessages, config, agentId, sessionId, batch);
        return Mono.defer(
                () -> {
                    String id = UUID.randomUUID().toString();
                    AtomicBoolean cancelled = new AtomicBoolean();
                    // The execution is acquired before compaction/start is recorded, so a cancel at
                    // any later point runs the cleanup within the cancel signal itself, ahead of
                    // the invocation cleanup that ends the run and closes the journal.
                    return Mono.usingWhen(
                                    Mono.just(new CompactionExecution(id)),
                                    execution ->
                                            startCompaction(
                                                            recorder,
                                                            execution,
                                                            beforeMsgCount,
                                                            beforeTokenCount,
                                                            conversationMessages)
                                                    .then(
                                                            Mono.defer(
                                                                    () -> {
                                                                        // A subscriber may cancel
                                                                        // while handling STARTED:
                                                                        // do not start the summary
                                                                        // call after that.
                                                                        if (cancelled.get())
                                                                            return Mono.error(
                                                                                    new CancellationException(
                                                                                            "Compaction"
                                                                                                + " cancelled"
                                                                                                + " before"
                                                                                                + " it started"));
                                                                        return compactCandidate(
                                                                                rc,
                                                                                conversationMessages,
                                                                                config,
                                                                                agentId,
                                                                                sessionId,
                                                                                batch);
                                                                    }))
                                                    .doOnSuccess(execution.result::set),
                                    execution ->
                                            endCompaction(
                                                    rc,
                                                    execution,
                                                    "completed",
                                                    null,
                                                    beforeMsgCount,
                                                    beforeTokenCount,
                                                    conversationMessages),
                                    (execution, error) ->
                                            endCompaction(
                                                    rc,
                                                    execution,
                                                    isCancellation(error) ? "cancelled" : "failed",
                                                    error,
                                                    beforeMsgCount,
                                                    beforeTokenCount,
                                                    conversationMessages),
                                    execution ->
                                            endCompaction(
                                                    rc,
                                                    execution,
                                                    "cancelled",
                                                    null,
                                                    beforeMsgCount,
                                                    beforeTokenCount,
                                                    conversationMessages))
                            .doOnCancel(() -> cancelled.set(true));
                });
    }

    /** Records {@code compaction/start}, then emits STARTED once the journal accepted it. */
    private Mono<Void> startCompaction(
            InvocationRecorder recorder,
            CompactionExecution execution,
            int beforeMsgCount,
            long beforeTokenCount,
            List<Msg> conversationMessages) {
        return Mono.defer(
                        () -> {
                            if (recorder == null) return Mono.<Void>empty();
                            recorder.append(
                                    "compaction/start",
                                    Map.of(
                                            "compactionId",
                                            execution.id,
                                            "inputMessages",
                                            conversationMessages));
                            execution.recorded = true;
                            return recorder.flush();
                        })
                .doOnSuccess(
                        ignored -> {
                            execution.reported = true;
                            report(
                                    COMPACTION_STARTED_EVENT,
                                    Map.copyOf(
                                            compactionPayload(
                                                    execution.id,
                                                    beforeMsgCount,
                                                    beforeTokenCount)));
                        });
    }

    private static boolean isCancellation(Throwable error) {
        // A provider timeout surfaces as ModelException wrapping a TimeoutException; treat it as
        // a compaction failure, not a cancelled call.
        return !containsType(error, TimeoutException.class)
                && (error instanceof CancellationException || Exceptions.isCancel(error));
    }

    private static boolean containsType(Throwable error, Class<? extends Throwable> type) {
        IdentityHashMap<Throwable, Boolean> visited = new IdentityHashMap<>();
        Throwable current = error;
        while (current != null && visited.put(current, Boolean.TRUE) == null) {
            if (type.isInstance(current)) return true;
            current = current.getCause();
        }
        return false;
    }

    /**
     * Reports the outcome to subscribers, then records it in the thread journal, each only when
     * the matching start was reported or recorded. Only a completed compaction carries the after
     * counts. FINISHED is emitted before the record write, and emitter/metric failures stay
     * isolated; a failed {@code compaction/end} record propagates as a {@link JournalException} so
     * callers never mistake an unrecorded compaction for a recorded one, with the original
     * compaction error attached as suppressed when both fail.
     */
    private Mono<Void> endCompaction(
            RuntimeContext rc,
            CompactionExecution execution,
            String status,
            Throwable error,
            int beforeMsgCount,
            long beforeTokenCount,
            List<Msg> fallback) {
        return Mono.defer(
                () -> {
                    Map<String, Object> payload =
                            compactionPayload(execution.id, beforeMsgCount, beforeTokenCount);
                    payload.put("status", status);
                    if ("completed".equals(status)) {
                        try {
                            List<Msg> after = execution.afterMessages(fallback);
                            payload.put("afterMsgCount", after.size());
                            payload.put("afterTokenCount", tokenCounter.applyAsLong(after));
                        } catch (RuntimeException metricsError) {
                            payload.remove("afterMsgCount");
                            payload.remove("afterTokenCount");
                            log.warn(
                                    "Could not compute compaction metrics for {}",
                                    execution.id,
                                    metricsError);
                        }
                    }
                    // Subscribers get an immutable view: a mutated value must not change the
                    // journal record below.
                    if (execution.reported) report(COMPACTION_FINISHED_EVENT, Map.copyOf(payload));
                    var recorder = InvocationRecorder.from(rc);
                    if (!execution.recorded || (error != null && JournalException.causedBy(error)))
                        return Mono.empty();
                    return recorder.record("compaction/end", payload)
                            .onErrorResume(
                                    recordError -> {
                                        // A journal failure must stay observable: the write
                                        // propagates regardless of the compaction outcome, so
                                        // callers can never mistake an unrecorded compaction
                                        // for a recorded one (D-007). When the compaction
                                        // itself also failed, keep that error as suppressed.
                                        if (error != null && recordError != error)
                                            recordError.addSuppressed(error);
                                        return Mono.error(recordError);
                                    });
                });
    }

    private void report(String name, Map<String, Object> payload) {
        if (events == null) return;
        try {
            events.emit(new CustomEvent(name, payload));
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable error) {
            // Reporting is best-effort: a failing subscriber or emitter must never turn a
            // compaction failure or replace its result.
            log.warn("Failed to report compaction event {}", name, error);
        }
    }

    /** Fields known before any compaction work runs; shared by the started and finished events. */
    private static Map<String, Object> compactionPayload(
            String compactionId, int beforeMsgCount, long beforeTokenCount) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("compactionId", compactionId);
        payload.put("beforeMsgCount", beforeMsgCount);
        payload.put("beforeTokenCount", beforeTokenCount);
        return payload;
    }

    private static final class CompactionExecution {
        private final String id;
        private final AtomicReference<Optional<List<Msg>>> result = new AtomicReference<>();

        /** {@code compaction/start} was appended to the journal. */
        private volatile boolean recorded;

        /** STARTED was emitted to subscribers. */
        private volatile boolean reported;

        private CompactionExecution(String id) {
            this.id = id;
        }

        private List<Msg> afterMessages(List<Msg> fallback) {
            Optional<List<Msg>> compacted = result.get();
            return compacted == null
                    ? fallback == null ? List.of() : fallback
                    : compacted.orElse(fallback == null ? List.of() : fallback);
        }
    }

    private Mono<Optional<List<Msg>>> compactCandidate(
            RuntimeContext rc,
            List<Msg> conversationMessages,
            CompactionConfig config,
            String agentId,
            String sessionId,
            Batch batch) {

        if (conversationMessages == null || conversationMessages.isEmpty()) {
            return Mono.just(Optional.empty());
        }

        if (config.getStrategy() != null
                && shouldCompact(
                        conversationMessages,
                        tokenCounter.applyAsLong(conversationMessages),
                        config,
                        batch.proactive)) {
            return Mono.defer(
                            () ->
                                    config.getStrategy()
                                            .compact(
                                                    new ConversationCompactionStrategy.Request(
                                                            rc,
                                                            conversationMessages,
                                                            agentId,
                                                            sessionId,
                                                            config.triggerTokensFor(
                                                                    batch.proactive))))
                    .switchIfEmpty(
                            Mono.error(
                                    new IllegalStateException(
                                            "empty compaction strategy publisher")))
                    .flatMap(
                            candidate ->
                                    candidate.isPresent()
                                            ? strategyResult(candidate, conversationMessages, batch)
                                            : compactStandard(
                                                    rc,
                                                    conversationMessages,
                                                    config,
                                                    agentId,
                                                    sessionId,
                                                    batch));
        }
        return compactStandard(rc, conversationMessages, config, agentId, sessionId, batch);
    }

    private Mono<Optional<List<Msg>>> strategyResult(
            Optional<List<Msg>> candidate, List<Msg> original, Batch batch) {
        if (batch == Batch.NONE) return Mono.just(candidate);
        List<Msg> proposed = candidate.orElseThrow();
        if (batch.preservesBatch(original, proposed)) {
            if (!batch.proactive) return Mono.just(candidate);
            List<Msg> completed = batch.compressed(proposed, original.size());
            if (tokenCounter.applyAsLong(completed) < tokenCounter.applyAsLong(original)) {
                return Mono.just(Optional.of(completed));
            }
        }
        return Mono.just(Optional.of(batch.finish(original, "failed")));
    }

    private Mono<Optional<List<Msg>>> compactStandard(
            RuntimeContext rc,
            List<Msg> conversationMessages,
            CompactionConfig config,
            String agentId,
            String sessionId,
            Batch batch) {
        // Step 1a: Lightweight arg truncation (non-LLM).
        // Step 1b: Aggregate tool-result pruning (non-LLM).
        List<Msg> messages =
                pruneToolResults(
                        truncateArgs(conversationMessages, config.getTruncateArgsConfig()),
                        config.getPruneConfig());

        long totalTokens = tokenCounter.applyAsLong(messages);
        if (!shouldCompact(messages, totalTokens, config, batch.proactive)) {
            return Mono.just(
                    notLongEnough(
                            messages,
                            conversationMessages,
                            batch,
                            totalTokens,
                            config.triggerTokensFor(batch.proactive)));
        }

        int cutoff = determineCutoffIndex(messages, totalTokens, config);
        if (batch != Batch.NONE) cutoff = Math.min(cutoff, batch.start(messages));
        if (cutoff <= 0) {
            log.debug("Compaction triggered but safe cutoff is 0 — returning lightweight result");
            return Mono.just(
                    notLongEnough(
                            messages,
                            conversationMessages,
                            batch,
                            totalTokens,
                            config.triggerTokensFor(batch.proactive)));
        }

        // Keep prior summaries in the summarization input so each compaction builds on the
        // previous one, but exclude them from memory flushing to avoid duplicate extraction.
        CompactionPartition partition = partitionMessages(messages, cutoff);
        if (partition.skipSummarization()) {
            return Mono.just(
                    notLongEnough(
                            messages,
                            conversationMessages,
                            batch,
                            totalTokens,
                            config.triggerTokensFor(batch.proactive)));
        }
        List<Msg> summaryInput = partition.summaryInput();
        List<Msg> replacedPrefix = partition.replacedPrefix();
        List<Msg> tail = partition.tail();
        Msg carriedLatestUser = partition.carriedLatestUser();
        boolean hasUnseenTail = partition.hasUnseenTail();
        List<Msg> flushInput =
                filterSummaryMessages(replacedPrefix).stream()
                        .filter(message -> !excludedFromCompactionModelInput(message))
                        .toList();

        log.info(
                "Compaction triggered: total={} msgs / {} tokens, cutoff={}, keeping={} msgs",
                messages.size(),
                totalTokens,
                cutoff,
                tail.size());

        // Step 2: Flush long-term memories only from newly compacted raw messages (best-effort).
        Mono<Void> flushStep =
                config.isFlushBeforeCompact() && flushManager != null && !flushInput.isEmpty()
                        ? flushManager
                                .flushMemories(rc, flushInput)
                                .doOnSuccess(v -> log.debug("Memory flush before compaction done"))
                                .onErrorResume(
                                        e -> {
                                            if ((ExceptionUtils.containsInterruptedException(e)
                                                    || JournalException.causedBy(e))) {
                                                return Mono.error(e);
                                            }
                                            log.warn(
                                                    "Memory flush before compaction failed: {}",
                                                    e.getMessage());
                                            return Mono.empty();
                                        })
                        : Mono.empty();

        // Native logging already preserves all pre-compaction messages. Reference the logical
        // history API; never write another full transcript or expose private journal paths.
        String historyReference =
                InvocationRecorder.from(rc) == null
                        ? null
                        : "thread_history(agentId="
                                + JsonUtils.getJsonCodec().toJson(agentId)
                                + ", sessionId="
                                + JsonUtils.getJsonCodec().toJson(sessionId)
                                + ", threadId="
                                + JsonUtils.getJsonCodec().toJson(rc.getThreadId())
                                + ")";

        ZoneId zone = MessageDates.resolveClock(rc).getZone();
        LocalDate turnDate = MessageDates.resolveTurnDate(rc);
        CoveredDates coveredDates = extractCoveredDates(summaryInput, zone);

        // 主动请求可以提前生成摘要，但不能提前触发历史截断。
        String fallbackReference =
                !batch.proactive || shouldCompact(messages, totalTokens, config, false)
                        ? historyReference
                        : null;
        // Step 4: LLM summarization of prior summaries plus the newly compacted prefix. Only a
        // complete summary whose full candidate actually shrinks the conversation may replace
        // history; anything else keeps the lightweight reductions alone.
        Mono<Optional<String>> summaryStep = summarizePrefix(summaryInput, config, turnDate, zone);
        if (archivedHistory != null && fallbackReference != null) {
            summaryStep =
                    summaryStep.onErrorResume(
                            ContextBudgetExceededException.class,
                            error -> Mono.just(Optional.empty()));
        }
        return flushStep
                .then(summaryStep)
                .flatMap(
                        summary -> {
                            if (summary.isEmpty()) {
                                return withoutSummary(
                                        messages,
                                        conversationMessages,
                                        replacedPrefix,
                                        tail,
                                        fallbackReference,
                                        totalTokens,
                                        batch);
                            }
                            Map<String, Object> summaryMetadata = new LinkedHashMap<>();
                            summaryMetadata.put("context.summary_version", 1);
                            summaryMetadata.put(
                                    "context.covered_messages",
                                    replacedPrefix.stream().map(Msg::getId).toList());
                            summaryMetadata.put("context.summary_model", model.getModelName());
                            if (coveredDates.start() != null) {
                                summaryMetadata.put(
                                        MessageDates.METADATA_COVERED_DATE_START,
                                        coveredDates.start().toString());
                            }
                            if (coveredDates.end() != null) {
                                summaryMetadata.put(
                                        MessageDates.METADATA_COVERED_DATE_END,
                                        coveredDates.end().toString());
                            }
                            if (carriedLatestUser != null && carriedLatestUser.getId() != null) {
                                summaryMetadata.put(
                                        CARRIED_LATEST_USER_ID_METADATA_KEY,
                                        carriedLatestUser.getId());
                            }
                            Msg summaryMsg =
                                    buildSummaryMessage(
                                                    summary.get(),
                                                    historyReference,
                                                    hasUnseenTail,
                                                    carriedLatestUser != null,
                                                    coveredDates.latestTimestamp())
                                            .withMetadata(Map.copyOf(summaryMetadata));
                            List<Msg> compacted = new ArrayList<>();
                            compacted.add(summaryMsg);
                            compacted.addAll(tail);
                            if (batch.proactive)
                                compacted =
                                        batch.compressed(compacted, conversationMessages.size());
                            long candidateTokens = tokenCounter.applyAsLong(compacted);
                            if (candidateTokens >= totalTokens) {
                                log.warn(
                                        "Rejected summary candidate: {} tokens is not smaller than"
                                                + " the current {} tokens",
                                        candidateTokens,
                                        totalTokens);
                                return withoutSummary(
                                        messages,
                                        conversationMessages,
                                        replacedPrefix,
                                        tail,
                                        fallbackReference,
                                        totalTokens,
                                        batch);
                            }
                            log.info(
                                    "Compaction complete: {} msgs → 1"
                                            + " summary + {} tail = {}"
                                            + " total",
                                    messages.size(),
                                    tail.size(),
                                    compacted.size());
                            return Mono.just(Optional.of(compacted));
                        });
    }

    private Mono<Optional<List<Msg>>> withoutSummary(
            List<Msg> messages,
            List<Msg> original,
            List<Msg> prefix,
            List<Msg> tail,
            String historyReference,
            long totalTokens,
            Batch batch) {
        Optional<List<Msg>> lightweight = lightweightResult(messages, original, batch, "failed");
        if (archivedHistory == null || historyReference == null) {
            return Mono.just(lightweight);
        }
        int retainedSummaryIndex = -1;
        for (int i = prefix.size() - 1; i >= 0; i--) {
            if (SUMMARY_MSG_NAME.equals(prefix.get(i).getName())) {
                retainedSummaryIndex = i;
                break;
            }
        }
        List<Msg> removed = new ArrayList<>(prefix.size());
        for (int i = 0; i < prefix.size(); i++) {
            if (i != retainedSummaryIndex) {
                removed.add(prefix.get(i));
            }
        }
        if (removed.isEmpty()) {
            return Mono.just(lightweight);
        }
        List<Msg> truncated = new ArrayList<>();
        if (retainedSummaryIndex >= 0) {
            truncated.add(prefix.get(retainedSummaryIndex));
        }
        truncated.add(
                Msg.builder()
                        .role(MsgRole.USER)
                        .metadata(Map.of(Msg.METADATA_SYNTHETIC, true))
                        .textContent(
                                "Earlier conversation messages were removed from the working"
                                        + " context because summarization did not complete."
                                        + " Retrieve their contents with "
                                        + historyReference
                                        + ".")
                        .build());
        truncated.addAll(batch.proactive ? batch.finish(tail, "failed") : tail);
        if (tokenCounter.applyAsLong(truncated) >= totalTokens) {
            return Mono.just(lightweight);
        }
        return archivedHistory
                .apply(removed)
                .map(
                        archived -> {
                            if (!archived) return lightweight;
                            log.info(
                                    "Compaction retained the recent tail after summarization"
                                            + " failed");
                            return Optional.of(truncated);
                        });
    }

    private static Optional<List<Msg>> notLongEnough(
            List<Msg> messages, List<Msg> original, Batch batch, long tokens, int threshold) {
        String status = "not_long_enough";
        if (batch.proactive) {
            status +=
                    " estimated_tokens="
                            + (tokens >= 0 ? Long.toString(tokens) : "unknown")
                            + " threshold_tokens="
                            + (threshold > 0 ? Integer.toString(threshold) : "unknown");
        }
        return lightweightResult(messages, original, batch, status);
    }

    /** Lightweight reductions replace history only when they actually changed something. */
    private static Optional<List<Msg>> lightweightResult(
            List<Msg> messages, List<Msg> original, Batch batch, String status) {
        if (batch.proactive) return Optional.of(batch.finish(messages, status));
        return messages.equals(original) ? Optional.empty() : Optional.of(messages);
    }

    // -------------------------------------------------------------------------
    // Trigger logic
    // -------------------------------------------------------------------------

    private static boolean shouldCompact(
            List<Msg> messages, long totalTokens, CompactionConfig config, boolean proactive) {
        if (config.getTriggerMessages() > 0 && messages.size() >= config.getTriggerMessages()) {
            log.debug(
                    "Compaction trigger: message count {} >= {}",
                    messages.size(),
                    config.getTriggerMessages());
            return true;
        }
        int trigger = config.triggerTokensFor(proactive);
        if (trigger > 0 && totalTokens >= trigger) {
            log.debug("Compaction trigger: token count {} >= {}", totalTokens, trigger);
            return true;
        }
        return false;
    }

    // -------------------------------------------------------------------------
    // Cutoff / partition logic
    // -------------------------------------------------------------------------

    /**
     * Augments a conversation counter with a safe lower bound for its retained suffixes. The
     * sum of the per-message minimums, less the fixed credit, must be at most the full candidate
     * estimate. Full candidate estimates still decide which suffix fits.
     */
    public static ToLongFunction<List<Msg>> withTailLowerBound(
            ToLongFunction<List<Msg>> estimate, ToLongFunction<Msg> minimum, long fixedCredit) {
        return new BoundedTokenCounter(estimate, minimum, fixedCredit);
    }

    private record BoundedTokenCounter(
            ToLongFunction<List<Msg>> estimate, ToLongFunction<Msg> minimum, long fixedCredit)
            implements ToLongFunction<List<Msg>> {
        @Override
        public long applyAsLong(List<Msg> messages) {
            return estimate.applyAsLong(messages);
        }

        int firstPossibleTail(List<Msg> messages, int keepTokens) {
            long remaining = keepTokens + Math.min(fixedCredit, Long.MAX_VALUE - keepTokens);
            var suffix = messages.listIterator(messages.size());
            while (suffix.previousIndex() > 0) {
                int cutoff = suffix.nextIndex();
                if ((remaining -= minimum.applyAsLong(suffix.previous())) < 0) {
                    return cutoff;
                }
            }
            return 1;
        }
    }

    /**
     * Determines the cutoff index separating the prefix-to-summarize from the tail-to-keep.
     *
     * <p>The cutoff is adjusted so that ASSISTANT/TOOL pairs are never split.
     */
    private int determineCutoffIndex(
            List<Msg> messages, long totalTokens, CompactionConfig config) {
        int rawCutoff;
        if (config.getKeepTokens() > 0) {
            rawCutoff =
                    Math.min(
                            findTokenBasedCutoff(messages, totalTokens, config.getKeepTokens()),
                            messages.size() - 1);
        } else {
            // However small keepMessages is, the newest message always survives verbatim:
            // a request reduced to a summary alone leaves the model no actionable message
            // (and would swallow the iteration-limit fallback's closing instruction).
            rawCutoff =
                    Math.min(
                            findMessageBasedCutoff(messages, config.getKeepMessages()),
                            messages.size() - 1);
        }
        return findSafeCutoffPoint(messages, rawCutoff);
    }

    /** Returns the earliest index such that {@code messages[index:]} fits within the token budget. */
    private int findTokenBasedCutoff(List<Msg> messages, long totalTokens, int keepTokens) {
        if (totalTokens <= keepTokens) {
            return 0;
        }
        // Dropping todo_write receipts can expand task projections, so remaining candidates still
        // require full measurement in order.
        int start =
                tokenCounter instanceof BoundedTokenCounter bounded
                        ? bounded.firstPossibleTail(messages, keepTokens)
                        : 1;
        for (int index = start; index < messages.size(); index++) {
            if (tokenCounter.applyAsLong(messages.subList(index, messages.size())) <= keepTokens) {
                return index;
            }
        }
        return messages.size();
    }

    /** Returns the cutoff that keeps the last {@code keepMessages} messages verbatim. */
    private static int findMessageBasedCutoff(List<Msg> messages, int keepMessages) {
        if (messages.size() <= keepMessages) {
            return 0;
        }
        return messages.size() - keepMessages;
    }

    private record CompactionPartition(
            List<Msg> summaryInput,
            List<Msg> replacedPrefix,
            List<Msg> tail,
            Msg carriedLatestUser,
            boolean hasUnseenTail,
            boolean skipSummarization) {}

    private static CompactionPartition partitionMessages(List<Msg> messages, int cutoff) {
        List<Msg> summaryInput = new ArrayList<>(messages.subList(0, cutoff));
        List<Msg> replacedPrefix = new ArrayList<>(summaryInput);
        List<Msg> tail = new ArrayList<>(messages.subList(cutoff, messages.size()));

        int latestUser = findLatestUserInput(messages);
        Msg latestUserMsg = latestUser >= 0 ? messages.get(latestUser) : null;
        boolean alreadyCarriedInPrefix =
                latestUserMsg != null
                        && latestUser <= cutoff
                        && hasCarriedLatestUser(
                                messages.subList(0, Math.min(latestUser, cutoff)), latestUserMsg);

        Msg carriedLatestUser = null;
        if (latestUser >= 0 && latestUser == cutoff - 1 && !alreadyCarriedInPrefix) {
            // Adjacent to tail and not yet seen by a prior summary: shifting the split boundary
            // avoids both a hole and overlap.
            Msg latest = summaryInput.remove(latestUser);
            replacedPrefix.remove(latestUser);
            tail.add(0, latest);
        } else if (latestUser >= 0 && latestUser < cutoff) {
            // Keep the latest user input in summaryInput so subsequent AI/Tool turns (or a prior
            // summary that already carried it) retain their Human provenance, while still
            // carrying it verbatim in the preserved tail.
            carriedLatestUser = replacedPrefix.remove(latestUser);
            tail.add(0, carriedLatestUser);
        } else if (latestUser == cutoff && alreadyCarriedInPrefix) {
            // The latest user message is already at tail[0] and was included in a prior summary
            // in the prefix; include it in summaryInput if summarization proceeds.
            carriedLatestUser = latestUserMsg;
            summaryInput.add(carriedLatestUser);
        }

        boolean skipSummarization =
                replacedPrefix.isEmpty()
                        || (alreadyCarriedInPrefix
                                && filterSummaryMessages(replacedPrefix).isEmpty());
        boolean hasUnseenTail = carriedLatestUser != null ? tail.size() > 1 : !tail.isEmpty();

        return new CompactionPartition(
                summaryInput,
                replacedPrefix,
                tail,
                carriedLatestUser,
                hasUnseenTail,
                skipSummarization);
    }

    private static boolean hasCarriedLatestUser(List<Msg> prefix, Msg latestUserMsg) {
        String latestUserId = latestUserMsg.getId();
        if (latestUserId == null) {
            return false;
        }
        for (Msg msg : prefix) {
            if (SUMMARY_MSG_NAME.equals(msg.getName())
                    && msg.getMetadata() != null
                    && latestUserId.equals(
                            msg.getMetadata().get(CARRIED_LATEST_USER_ID_METADATA_KEY))) {
                return true;
            }
        }
        return false;
    }

    private static int findLatestUserInput(List<Msg> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            Msg msg = messages.get(i);
            if (msg.getRole() == MsgRole.USER
                    && !SUMMARY_MSG_NAME.equals(msg.getName())
                    && !Boolean.TRUE.equals(msg.getMetadata().get(Msg.METADATA_SYNTHETIC))
                    && !Boolean.TRUE.equals(msg.getMetadata().get("synthetic"))) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Adjusts the cutoff to avoid splitting ASSISTANT tool-call/TOOL-result pairs.
     *
     * <p>If the message at {@code cutoffIndex} has role TOOL, we search backward for the
     * ASSISTANT message whose tool-use blocks correspond to those tool results and move the
     * cutoff to include that ASSISTANT message in the prefix (i.e., cut before it).
     *
     */
    private static int findSafeCutoffPoint(List<Msg> messages, int cutoffIndex) {
        if (cutoffIndex <= 0 || cutoffIndex >= messages.size()) {
            return cutoffIndex;
        }

        Msg atCutoff = messages.get(cutoffIndex);
        if (atCutoff.getRole() != MsgRole.TOOL) {
            return cutoffIndex;
        }

        // Collect tool-call IDs from consecutive TOOL messages at/after the cutoff
        List<String> toolCallIds = new ArrayList<>();
        int idx = cutoffIndex;
        while (idx < messages.size() && messages.get(idx).getRole() == MsgRole.TOOL) {
            for (ContentBlock block : messages.get(idx).getContent()) {
                if (block instanceof ToolResultBlock tr && tr.getId() != null) {
                    toolCallIds.add(tr.getId());
                }
            }
            idx++;
        }

        if (toolCallIds.isEmpty()) {
            // No IDs found — advance past all TOOL messages to avoid orphaned results
            return idx;
        }

        // Search backward for the ASSISTANT message that issued those tool calls
        for (int i = cutoffIndex - 1; i >= 0; i--) {
            Msg msg = messages.get(i);
            if (msg.getRole() == MsgRole.ASSISTANT) {
                for (ContentBlock block : msg.getContent()) {
                    if (block instanceof ToolUseBlock tu && toolCallIds.contains(tu.getId())) {
                        // Move the cutoff to just before this ASSISTANT message
                        return i;
                    }
                }
            }
        }

        // Fallback: advance past all TOOL messages
        return idx;
    }

    // -------------------------------------------------------------------------
    // Summarization
    // -------------------------------------------------------------------------

    /**
     * Summarizes the prefix and validates the output can replace history.
     *
     * <p>The summary is rejected when the model emitted tool calls, stopped at an output-token
     * limit, reported an incomplete or content-filtered response, or produced no text. A missing
     * or unrecognized finish reason is accepted so
     * providers that do not report one keep working. Rejection yields {@code Optional.empty()}
     * rather than an error, so already-successful lightweight reductions still apply.
     */
    private Mono<Optional<String>> summarizePrefix(
            List<Msg> prefix, CompactionConfig config, LocalDate turnDate, ZoneId zone) {
        List<String> parts = renderSummaryMessages(prefix, turnDate, zone);
        if (parts.isEmpty()) {
            return Mono.just(Optional.of("No previous conversation history."));
        }

        return Mono.defer(() -> summarizeBatch(parts, "", config.getSummaryPrompt()));
    }

    private Mono<Optional<String>> summarizeBatch(
            List<String> parts, String prior, String template) {
        String formatted = prior + String.join("\n\n", parts);
        String prompt = template.replace("{messages}", formatted);

        List<Msg> summarizationInput =
                List.of(
                        Msg.builder()
                                .role(MsgRole.USER)
                                .content(TextBlock.builder().text(prompt).build())
                                .build());

        return ContextModelCalls.auxiliary(model, summarizationInput)
                .reduce(
                        new SummaryCollection(),
                        (collection, resp) -> {
                            collection.accept(resp);
                            return collection;
                        })
                .map(SummaryCollection::toValidatedSummary)
                .onErrorResume(
                        ContextBudgetExceededException.class,
                        error -> {
                            if (parts.size() > 1) {
                                int split = parts.size() / 2;
                                List<String> first = parts.subList(0, split);
                                List<String> rest =
                                        carryDateHeader(first, parts.subList(split, parts.size()));
                                return summarizeInOrder(first, rest, prior, template);
                            }
                            if (parts.isEmpty() || !template.contains("{messages}")) {
                                return Mono.error(error);
                            }
                            String part = parts.get(0);
                            int bodyStart = dateHeaderPrefixLength(part);
                            int labelEnd = part.indexOf(": ", bodyStart);
                            if (labelEnd < 0) {
                                return Mono.error(error);
                            }
                            int heading = labelEnd + 2;
                            int split = heading + (part.length() - heading) / 2;
                            if (split > heading && Character.isLowSurrogate(part.charAt(split))) {
                                split--;
                            }
                            String rest =
                                    part.substring(0, heading)
                                            + "[continued] "
                                            + part.substring(split);
                            if (split <= heading || rest.length() >= part.length()) {
                                return Mono.error(error);
                            }
                            return summarizeInOrder(
                                    List.of(part.substring(0, split)),
                                    List.of(rest),
                                    prior,
                                    template);
                        });
    }

    private static List<String> carryDateHeader(List<String> first, List<String> rest) {
        if (rest.isEmpty() || rest.get(0).startsWith("Date: ")) {
            return rest;
        }
        for (int i = first.size() - 1; i >= 0; i--) {
            String header = extractDateHeader(first.get(i));
            if (header != null) {
                List<String> carried = new ArrayList<>(rest);
                carried.set(0, header + "\n\n" + carried.get(0));
                return carried;
            }
        }
        return rest;
    }

    private static String extractDateHeader(String part) {
        int end = dateHeaderPrefixLength(part);
        return end == 0 ? null : part.substring(0, end - 2);
    }

    private static int dateHeaderPrefixLength(String part) {
        if (!part.startsWith("Date: ")) {
            return 0;
        }
        int sep = part.indexOf("\n\n");
        return sep < 0 ? 0 : sep + 2;
    }

    private Mono<Optional<String>> summarizeInOrder(
            List<String> first, List<String> rest, String prior, String template) {
        return summarizeBatch(first, prior, template)
                .flatMap(
                        summary -> {
                            if (summary.isEmpty()) return Mono.just(summary);
                            String carried =
                                    escapeTranscriptLabels("PriorSummary: " + summary.get())
                                            + "\n\n";
                            return summarizeBatch(rest, carried, template);
                        });
    }

    /** Accumulates one summary call's streamed output together with its terminal state. */
    private static final class SummaryCollection {
        private final StringBuilder text = new StringBuilder();
        private boolean sawToolUse;
        private String finishReason;
        private Map<String, Object> finishMetadata = Map.of();

        void accept(ChatResponse response) {
            if (response.getContent() != null) {
                for (ContentBlock block : response.getContent()) {
                    if (block instanceof TextBlock tb) {
                        text.append(tb.getText());
                    } else if (block instanceof ToolUseBlock) {
                        sawToolUse = true;
                    }
                }
            }
            if (response.getFinishReason() != null && !response.getFinishReason().isBlank()) {
                finishReason = response.getFinishReason();
                finishMetadata = response.getMetadata() == null ? Map.of() : response.getMetadata();
            }
        }

        Optional<String> toValidatedSummary() {
            if (FinishReasons.indicatesOutputLimit(finishReason, finishMetadata)) {
                log.warn("Rejected summary: output stopped at the provider token limit");
                return Optional.empty();
            }
            if ("incomplete".equalsIgnoreCase(finishReason)
                    || "content_filter".equalsIgnoreCase(finishReason)) {
                log.warn(
                        "Rejected summary: provider reported incomplete output ({})", finishReason);
                return Optional.empty();
            }
            if (sawToolUse) {
                log.warn("Rejected summary: model returned tool calls");
                return Optional.empty();
            }
            String summary = text.toString().strip();
            if (summary.isBlank()) {
                log.warn("Rejected summary: model returned no text content");
                return Optional.empty();
            }
            return Optional.of(summary);
        }
    }

    /**
     * Formats a list of messages as a human-readable text block for the summarization LLM.
     *
     * <p>Tool calls retain their names and argument previews; tool results retain their names,
     * error state, and head+tail previews. Documents retain a reference (name, MIME type, and
     * where the bytes live) so a compacted conversation still records that a file was part of it.
     * Omitted content is marked explicitly. Line-start occurrences of transcript labels inside
     * a message body are backslash-escaped so quoted text cannot masquerade as a message
     * boundary.
     */
    static String formatMessagesForSummary(List<Msg> messages) {
        ZoneId zone = ZoneId.systemDefault();
        return formatMessagesForSummary(messages, LocalDate.now(zone), zone);
    }

    static String formatMessagesForSummary(List<Msg> messages, LocalDate turnDate, ZoneId zone) {
        return String.join("\n\n", renderSummaryMessages(messages, turnDate, zone));
    }

    private static List<String> renderSummaryMessages(
            List<Msg> messages, LocalDate turnDate, ZoneId zone) {
        ZoneId effectiveZone = zone != null ? zone : ZoneId.systemDefault();
        List<RenderedMessage> rendered = new ArrayList<>();
        Set<LocalDate> observedDates = new LinkedHashSet<>();
        for (Msg m : messages) {
            if (m.getRole() == null
                    || m.getRole() == MsgRole.SYSTEM
                    || excludedFromCompactionModelInput(m)) {
                continue;
            }
            String text = renderMessageForSummary(m);
            if (text.isBlank()) {
                continue;
            }
            rendered.add(new RenderedMessage(m, text));
            MessageDates.DateRange range = messageDateRange(m, effectiveZone);
            if (range != null) {
                observedDates.add(range.start());
                observedDates.add(range.end());
            }
        }
        boolean includeDates =
                observedDates.size() >= 2
                        || (turnDate != null
                                && observedDates.stream().anyMatch(d -> d.isBefore(turnDate)));
        if (!includeDates) {
            return rendered.stream().map(RenderedMessage::text).toList();
        }

        List<String> chunks = new ArrayList<>(rendered.size());
        LocalDate currentDate = null;
        for (RenderedMessage entry : rendered) {
            Msg m = entry.message();
            MessageDates.DateRange range = messageDateRange(m, effectiveZone);
            String dateHeader = null;
            if (range != null) {
                if (SUMMARY_MSG_NAME.equals(m.getName())) {
                    dateHeader = "Date: " + range.format();
                    currentDate = range.isSingleDay() ? range.end() : null;
                } else if (!range.start().equals(currentDate)) {
                    dateHeader = "Date: " + MessageDates.formatDate(range.start());
                    currentDate = range.start();
                }
            }
            chunks.add(dateHeader != null ? dateHeader + "\n\n" + entry.text() : entry.text());
        }
        return chunks;
    }

    private record RenderedMessage(Msg message, String text) {}

    private record CoveredDates(LocalDate start, LocalDate end, String latestTimestamp) {}

    private static CoveredDates extractCoveredDates(List<Msg> messages, ZoneId zone) {
        LocalDate earliest = null;
        LocalDate latest = null;
        String latestTimestamp = null;
        for (Msg msg : messages) {
            if (msg.getRole() == MsgRole.SYSTEM || excludedFromCompactionModelInput(msg)) {
                continue;
            }
            MessageDates.DateRange range = messageDateRange(msg, zone);
            if (range == null) {
                continue;
            }
            if (earliest == null || range.start().isBefore(earliest)) {
                earliest = range.start();
            }
            if (latest == null || !range.end().isBefore(latest)) {
                latest = range.end();
                if (msg.getTimestamp() != null
                        && !msg.getTimestamp().isBlank()
                        && MessageDates.parseDate(msg.getTimestamp(), zone) != null) {
                    latestTimestamp = msg.getTimestamp();
                }
            }
        }
        return new CoveredDates(earliest, latest, latestTimestamp);
    }

    private static MessageDates.DateRange messageDateRange(Msg msg, ZoneId zone) {
        if (SUMMARY_MSG_NAME.equals(msg.getName())) {
            return MessageDates.resolveSummaryDateRange(msg, zone);
        }
        LocalDate date = MessageDates.parseDate(msg.getTimestamp(), zone);
        return date == null ? null : new MessageDates.DateRange(date, date);
    }

    private static boolean excludedFromCompactionModelInput(Msg message) {
        Map<String, Object> metadata = message.getMetadata();
        return metadata != null
                && Boolean.TRUE.equals(metadata.get(Msg.METADATA_SYNTHETIC))
                && Boolean.TRUE.equals(metadata.get(EXCLUDE_FROM_MODEL_INPUT_METADATA_KEY));
    }

    private static final int SUMMARY_PREVIEW_CHARS = 600;

    private static String renderMessageForSummary(Msg msg) {
        // Prior summaries and synthetic messages can carry USER role without being user
        // speech, so label them distinctly in the transcript.
        String roleLabel =
                SUMMARY_MSG_NAME.equals(msg.getName())
                        ? "PriorSummary"
                        : msg.getMetadata() != null
                                        && Boolean.TRUE.equals(
                                                msg.getMetadata().get(Msg.METADATA_SYNTHETIC))
                                ? "FrameworkMessage"
                                : switch (msg.getRole()) {
                                    case USER -> "Human";
                                    case ASSISTANT -> "AI";
                                    case TOOL -> "Tool";
                                    default -> msg.getRole().name();
                                };

        StringBuilder sb = new StringBuilder(roleLabel).append(": ");
        boolean first = true;
        for (ContentBlock block : msg.getContent()) {
            if (!first) sb.append(" ");
            first = false;
            if (block instanceof TextBlock tb && tb.getText() != null && !tb.getText().isBlank()) {
                sb.append(tb.getText().strip());
            } else if (block instanceof ToolUseBlock tu) {
                sb.append("[tool_call: ")
                        .append(tu.getName())
                        .append(" ")
                        .append(renderToolArgsForSummary(tu))
                        .append("]");
            } else if (block instanceof ToolResultBlock tr) {
                sb.append("[tool_result: ").append(tr.getName() != null ? tr.getName() : "?");
                if (tr.getState() == ToolResultState.ERROR) {
                    sb.append(" (error)");
                }
                sb.append("] ");
                sb.append(buildPrunePreview(extractToolResultText(tr), SUMMARY_PREVIEW_CHARS));
                for (DocumentBlock doc : extractToolResultDocuments(tr)) {
                    sb.append(" ").append(DocumentReferenceRenderer.render(doc));
                }
            } else if (block instanceof DocumentBlock doc) {
                sb.append(DocumentReferenceRenderer.render(doc));
            }
        }
        // Escape label-like line starts inside the body (the message's own leading label is
        // excluded by the \A lookahead) so quoted labels cannot masquerade as message boundaries.
        return escapeTranscriptLabels(sb.toString().strip());
    }

    private static String escapeTranscriptLabels(String text) {
        return text.replaceAll(
                "(?m)^(?!\\A)(Human|AI|Tool|PriorSummary|FrameworkMessage|Date):", "\\\\$1:");
    }

    /** Keep every argument name and short value; abbreviate large values individually. */
    private static String renderToolArgsForSummary(ToolUseBlock toolUse) {
        String json = JsonUtils.resolveToolCallArgsJson(toolUse);
        if (json.length() <= SUMMARY_PREVIEW_CHARS) {
            return json;
        }
        var codec = JsonUtils.getJsonCodec();
        Map<?, ?> args = codec.fromJson(json, Map.class);
        return args.entrySet().stream()
                .map(
                        entry ->
                                codec.toJson(entry.getKey())
                                        + ":"
                                        + buildPrunePreview(
                                                codec.toJson(entry.getValue()),
                                                SUMMARY_PREVIEW_CHARS))
                .collect(Collectors.joining(",", "{", "}"));
    }

    private static String extractToolResultText(ToolResultBlock tr) {
        if (tr.getOutput() == null) return "";
        return tr.getOutput().stream()
                .filter(TextBlock.class::isInstance)
                .map(b -> ((TextBlock) b).getText())
                .filter(t -> t != null && !t.isBlank())
                .collect(Collectors.joining(" "));
    }

    /**
     * Collects the documents of a tool result.
     *
     * <p>They are rendered outside the preview budget on purpose: a long result would otherwise
     * truncate the reference away and the attachment would disappear from the summary again.
     */
    private static List<DocumentBlock> extractToolResultDocuments(ToolResultBlock tr) {
        if (tr.getOutput() == null) return List.of();
        return tr.getOutput().stream()
                .filter(DocumentBlock.class::isInstance)
                .map(DocumentBlock.class::cast)
                .toList();
    }

    // -------------------------------------------------------------------------
    // Summary message construction
    // -------------------------------------------------------------------------

    /**
     * Builds a USER message carrying the summary.
     *
     * <p>When a native session is active, include its logical history lookup. Otherwise use a
     * summary without claiming that a durable full history exists.
     *
     * <p>Both variants carry the same continuation preamble: the summary is established
     * background, and the model continues from it directly — no recap, no fresh greeting, no
     * mention of the summarization step itself. When unseen post-cutoff messages follow ({@code
     * hasUnseenTail}), a closing note states that those messages are newer than the summary, which
     * was written without seeing them. When {@code carriedLatestUser} is {@code true}, the note
     * clarifies that the first following user message was carried forward verbatim and was already
     * included in the summary above.
     *
     * <p>The message name is set to {@link #SUMMARY_MSG_NAME} so hooks can identify generated
     * summaries, and the stable content-based ID keeps repeated summaries identifiable.
     */
    static Msg buildSummaryMessage(String summary, String historyReference, boolean preservedTail) {
        return buildSummaryMessage(summary, historyReference, preservedTail, false);
    }

    /**
     * Builds a USER summary message, distinguishing a carried-forward latest user message (already
     * included in the summary) from unseen post-cutoff tail messages.
     *
     * @param summary condensed summary text produced by the summarization model
     * @param historyReference optional logical history lookup hint, or {@code null}
     * @param hasUnseenTail whether any post-cutoff messages not seen by the summary follow
     * @param carriedLatestUser whether {@code tail[0]} is the latest genuine user message carried
     *     forward verbatim after also being included in the summarization input
     */
    static Msg buildSummaryMessage(
            String summary,
            String historyReference,
            boolean hasUnseenTail,
            boolean carriedLatestUser) {
        return buildSummaryMessage(
                summary, historyReference, hasUnseenTail, carriedLatestUser, null);
    }

    static Msg buildSummaryMessage(
            String summary,
            String historyReference,
            boolean hasUnseenTail,
            boolean carriedLatestUser,
            String coveredTimestamp) {
        String historyHint =
                historyReference == null
                        ? ""
                        : "Earlier conversation details are retrievable with "
                                + historyReference
                                + ".\n\n";
        String content =
                "You are continuing a conversation that has been summarized.\n\n"
                        + historyHint
                        + "A condensed summary of the conversation so far follows. Treat it as "
                        + "established background: continue the work directly — do not recap the "
                        + "summary, do not greet the user anew, and do not mention the "
                        + "summarization.\n\n<summary>\n"
                        + summary
                        + "\n</summary>";
        if (carriedLatestUser && hasUnseenTail) {
            content +=
                    "\n\nThe first user message following this summary is the latest user input "
                            + "carried forward verbatim so its exact wording and constraints "
                            + "remain intact (it was already included in the summary above). The "
                            + "remaining messages that follow it are the most recent messages from "
                            + "before compaction, kept verbatim — the summary was written without "
                            + "seeing them, so something it describes as pending may already be "
                            + "done there.";
        } else if (carriedLatestUser) {
            content +=
                    "\n\nThe user message that follows this summary is the latest user input "
                            + "carried forward verbatim so its exact wording and constraints "
                            + "remain intact (it was already included in the summary above).";
        } else if (hasUnseenTail) {
            content +=
                    "\n\nThe messages that follow this summary are the most recent messages "
                            + "from before compaction, kept verbatim. The summary was written "
                            + "without seeing them — something it describes as pending may "
                            + "already be done there.";
        }
        Msg.Builder builder =
                Msg.builder()
                        .id(buildSummaryMessageId(content))
                        .role(MsgRole.USER)
                        .name(SUMMARY_MSG_NAME)
                        .content(TextBlock.builder().text(content).build());
        if (coveredTimestamp != null && !coveredTimestamp.isBlank()) {
            builder.timestamp(coveredTimestamp);
        }
        return builder.build();
    }

    private static String buildSummaryMessageId(String content) {
        UUID stableId = UUID.nameUUIDFromBytes(content.getBytes(StandardCharsets.UTF_8));
        return SUMMARY_MSG_NAME + ":" + stableId;
    }

    // -------------------------------------------------------------------------
    // Summary message filtering (chained summarization support)
    // -------------------------------------------------------------------------

    /**
     * Removes previously injected summary messages from a list.
     *
     * <p>Prior summaries remain part of the next summarization input, but memory flushing must
     * only process the newly compacted raw messages to avoid duplicate extraction.
     */
    static List<Msg> filterSummaryMessages(List<Msg> messages) {
        return messages.stream()
                .filter(message -> !SUMMARY_MSG_NAME.equals(message.getName()))
                .collect(Collectors.toList());
    }

    // -------------------------------------------------------------------------
    // Argument truncation (pre-summarization, non-LLM)
    // -------------------------------------------------------------------------

    /**
     * Aggregate tool-result pruning: walks backward through TOOL messages, protects the most
     * recent {@code protectTokens} worth of tool output, then replaces older oversized tool
     * results with a head+tail preview when the total prunable amount exceeds
     * {@code minimumTokens}.
     *
     * <p>Non-LLM operation. Returns the original list if no pruning occurred. The pruned block
     * preserves existing metadata and execution state, and records an internal marker on each
     * pruned block to prevent rewriting that preview on later passes. Only the output text is
     * replaced with the preview, so consumers of markers such as
     * {@code agentscope.tool_result_evicted} or {@link ToolResultBlock#METADATA_SUSPENDED} keep
     * working. The preserved markers describe
     * the pre-prune payload, though: consumers must not assume the block text is the full
     * payload (e.g. an eviction pointer's referenced content is no longer inline after pruning).
     */
    List<Msg> pruneToolResults(List<Msg> messages, CompactionConfig.PruneConfig pruneConfig) {
        if (pruneConfig == null || messages == null || messages.isEmpty()) {
            return messages;
        }

        int protectBudget = pruneConfig.getProtectTokens();
        int maxChars = pruneConfig.getMaxOutputChars();
        Set<String> excluded = pruneConfig.getExcludedTools();

        long protectedTokens = 0;
        long prunableTokens = 0;
        List<int[]> toPrune = new ArrayList<>();

        for (int i = messages.size() - 1; i >= 0; i--) {
            Msg msg = messages.get(i);
            if (msg.getRole() != MsgRole.TOOL) {
                continue;
            }
            List<ContentBlock> blocks = msg.getContent();
            if (blocks == null) {
                continue;
            }
            for (int j = blocks.size() - 1; j >= 0; j--) {
                if (!(blocks.get(j) instanceof ToolResultBlock tr)) {
                    continue;
                }
                if (tr.getName() != null && excluded.contains(tr.getName())) {
                    continue;
                }
                if (tr.getOutput().stream()
                        .noneMatch(b -> b instanceof TextBlock text && !text.getText().isBlank())) {
                    continue;
                }
                // Charge this result only, not every sibling in a batched tool message.
                long tokens = toolResultTokenCounter.applyAsLong(msg.withContent(List.of(tr)));
                if (protectedTokens < protectBudget) {
                    protectedTokens += tokens;
                    continue;
                }
                // Count marked previews for protection, but never add them as candidates again.
                if (Boolean.TRUE.equals(tr.getMetadata().get(TOOL_RESULT_PRUNED_METADATA_KEY))) {
                    continue;
                }
                if (ToolResultPreview.textLength(tr.getOutput()) > maxChars) {
                    prunableTokens += tokens;
                    toPrune.add(new int[] {i, j});
                }
            }
        }

        if (prunableTokens < pruneConfig.getMinimumTokens() || toPrune.isEmpty()) {
            return messages;
        }

        List<Msg> result = new ArrayList<>(messages);
        for (int[] pos : toPrune) {
            int msgIdx = pos[0];
            int blockIdx = pos[1];
            Msg msg = result.get(msgIdx);
            List<ContentBlock> newBlocks = new ArrayList<>(msg.getContent());
            ToolResultBlock tr = (ToolResultBlock) newBlocks.get(blockIdx);
            Map<String, Object> metadata = new HashMap<>(tr.getMetadata());
            metadata.put(TOOL_RESULT_PRUNED_METADATA_KEY, Boolean.TRUE);
            ToolResultBlock pruned =
                    ToolResultBlock.builder()
                            .id(tr.getId())
                            .name(tr.getName())
                            .output(buildPrunePreview(tr.getOutput(), maxChars))
                            .metadata(metadata)
                            .state(tr.getState())
                            .executionDetails(tr.getExecutionDetails())
                            .build();
            newBlocks.set(blockIdx, pruned);
            result.set(
                    msgIdx,
                    Msg.builder()
                            .id(msg.getId())
                            .name(msg.getName())
                            .role(msg.getRole())
                            .content(newBlocks)
                            .metadata(msg.getMetadata())
                            .timestamp(msg.getTimestamp())
                            .usage(msg.getUsage())
                            .build());
        }

        log.info("Pruned {} tool results (~{} tokens freed)", toPrune.size(), prunableTokens);
        return result;
    }

    private static List<ContentBlock> buildPrunePreview(List<ContentBlock> blocks, int maxChars) {
        int half = maxChars / 2;
        int removed = ToolResultPreview.textLength(blocks) - 2 * half;
        return ToolResultPreview.create(
                blocks, half, "", "\n\n...(" + removed + " chars pruned)...\n\n");
    }

    private static String buildPrunePreview(String text, int maxChars) {
        if (text.length() <= (maxChars / 2) * 2) {
            return text;
        }
        return ((TextBlock)
                        buildPrunePreview(List.of(TextBlock.builder().text(text).build()), maxChars)
                                .get(0))
                .getText();
    }

    /**
     * Truncates large {@code ToolUseBlock} argument values in old messages.
     *
     * <p>This is a lightweight, non-LLM pass that fires at a separate (lower) threshold
     * than full summarization. Only messages before the keep window are modified; recent
     * messages are left intact.
     *
     * <p>When {@code truncateConfig} is {@code null}, the original list is returned unchanged.
     */
    List<Msg> truncateArgs(List<Msg> messages, TruncateArgsConfig truncateConfig) {
        if (truncateConfig == null || messages == null || messages.isEmpty()) {
            return messages;
        }

        long totalTokens = tokenCounter.applyAsLong(messages);
        if (!shouldTruncateArgs(messages, totalTokens, truncateConfig)) {
            return messages;
        }

        int cutoff = determineTruncateCutoff(messages, totalTokens, truncateConfig);
        if (cutoff >= messages.size()) {
            return messages; // Nothing in the truncation window
        }

        boolean anyModified = false;
        List<Msg> result = new ArrayList<>(messages.size());
        for (int i = 0; i < messages.size(); i++) {
            Msg msg = messages.get(i);
            if (i < cutoff && msg.getRole() == MsgRole.ASSISTANT) {
                Msg truncated = truncateToolUseArgs(msg, truncateConfig);
                result.add(truncated);
                if (truncated != msg) {
                    anyModified = true;
                }
            } else {
                result.add(msg);
            }
        }

        if (anyModified) {
            log.debug("Arg truncation applied to messages before index {}", cutoff);
        }
        return anyModified ? result : messages;
    }

    private static boolean shouldTruncateArgs(
            List<Msg> messages, long totalTokens, TruncateArgsConfig cfg) {
        if (cfg.getTriggerMessages() > 0 && messages.size() >= cfg.getTriggerMessages()) {
            return true;
        }
        return cfg.getTriggerTokens() > 0 && totalTokens >= cfg.getTriggerTokens();
    }

    private int determineTruncateCutoff(
            List<Msg> messages, long totalTokens, TruncateArgsConfig cfg) {
        if (cfg.getKeepTokens() > 0) {
            return findTokenBasedCutoff(messages, totalTokens, cfg.getKeepTokens());
        }
        // Message-count keep window
        int keep = cfg.getKeepMessages();
        return Math.max(0, messages.size() - keep);
    }

    /**
     * Returns a copy of the message with large {@code ToolUseBlock} argument values shortened.
     * If no argument exceeds the limit, the original message reference is returned unchanged.
     */
    private static Msg truncateToolUseArgs(Msg msg, TruncateArgsConfig cfg) {
        List<ContentBlock> blocks = msg.getContent();
        if (blocks == null || blocks.isEmpty()) {
            return msg;
        }

        boolean anyModified = false;
        List<ContentBlock> newBlocks = new ArrayList<>(blocks.size());
        for (ContentBlock block : blocks) {
            if (block instanceof ToolUseBlock tu) {
                ToolUseBlock truncated = truncateToolUseBlock(tu, cfg);
                newBlocks.add(truncated);
                if (truncated != tu) {
                    anyModified = true;
                }
            } else {
                newBlocks.add(block);
            }
        }

        if (!anyModified) {
            return msg;
        }
        return msg.withContent(newBlocks);
    }

    /**
     * Returns a copy of the {@code ToolUseBlock} with large string arg values truncated,
     * or the original if no truncation was needed.
     */
    private static ToolUseBlock truncateToolUseBlock(ToolUseBlock tu, TruncateArgsConfig cfg) {
        // Provider replay metadata is authoritative for server tool calls.
        if (tu.isServerTool()) {
            return tu;
        }
        if (Boolean.TRUE.equals(tu.getMetadata().get(TOOL_ARGS_TRUNCATED_METADATA_KEY))) {
            return tu;
        }

        Map<String, Object> input = tu.getInput();
        if (input == null || input.isEmpty()) {
            return tu;
        }

        boolean anyModified = false;
        Map<String, Object> newInput = new HashMap<>(input);
        for (Map.Entry<String, Object> entry : input.entrySet()) {
            if (entry.getValue() instanceof String s && s.length() > cfg.getMaxArgLength()) {
                newInput.put(entry.getKey(), cfg.formatTruncatedArg(s.length()));
                anyModified = true;
            }
        }

        if (!anyModified) {
            return tu;
        }
        Map<String, Object> metadata = new HashMap<>(tu.getMetadata());
        metadata.put(TOOL_ARGS_TRUNCATED_METADATA_KEY, Boolean.TRUE);
        // Drop raw content so request formatters serialize the truncated input.
        return ToolUseBlock.builder()
                .id(tu.getId())
                .name(tu.getName())
                .input(newInput)
                .metadata(metadata)
                .state(tu.getState())
                .build();
    }
}
