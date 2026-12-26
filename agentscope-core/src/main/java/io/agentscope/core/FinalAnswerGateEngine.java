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

import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.CustomEvent;
import io.agentscope.core.event.DataBlockDeltaEvent;
import io.agentscope.core.event.DataBlockEndEvent;
import io.agentscope.core.event.DataBlockStartEvent;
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
import io.agentscope.core.journal.InvocationRecorder;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.middleware.FinalAnswerDecision;
import io.agentscope.core.middleware.FinalAnswerInput;
import io.agentscope.core.middleware.FinishReason;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.model.ChatUsage;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

/**
 * Per-call terminal stage of every agent call: referees the registered gate
 * chain — never itself a gate, hosting the accept landing for all three exits
 * (an empty chain releases immediately). Carries the chain's per-call state
 * and logic — the turn's retry count, cumulative usage, round correlation, and the
 * certified-delivery pipeline (chain consultation, retry re-entry and its transcript, audit,
 * projection).
 *
 * <p>Holds exactly two dependencies, both explicit at construction: the frozen gate
 * chain — its working data, the same immutable {@code middlewaresAt(ON_FINAL_ANSWER)}
 * list, never copied, held nowhere else in the call — and the {@code CallExecution},
 * its per-call services (context, memory, event publication, reasoning re-entry). No
 * agent reference — binding runs one way. This instance's state is confined to one
 * call, so concurrent calls on one agent stay isolated, and the gate middlewares it
 * consults are invoked as agent-agnostic singletons with a fresh {@link
 * FinalAnswerInput} per round.
 *
 * <p>Owns every certified-delivery mechanic: the public-stream guard
 * ({@link #publishEvent}), consultation, retry re-entry,
 * audit, the single accept landing, and the post-verdict projection.
 *
 * <p>Package-private on purpose: this is {@code ReActAgent}'s internal engine, not
 * public API — gates are written against {@link MiddlewareBase#onFinalAnswer}.
 *
 * @author shanhongyu
 */
final class FinalAnswerGateEngine {

    private static final Logger log = LoggerFactory.getLogger(FinalAnswerGateEngine.class);

    /**
     * The frozen gate chain ({@code ON_FINAL_ANSWER} participants in chain order) — the
     * engine's working data. The same immutable {@code middlewaresAt(ON_FINAL_ANSWER)}
     * list the agent built, held by reference (never copied); the engine is its only
     * per-call home, because only the engine consumes it.
     */
    private final List<MiddlewareBase> gates;

    /**
     * The call's {@code CallExecution} — the engine's only reach into this call's
     * services: context, memory, event publication, reasoning re-entry.
     */
    private final ReActAgent.CallExecution execution;

    /** Usage accumulated across all model calls of this call, fed to the gates. */
    ChatUsage cumulativeUsage;

    /**
     * Reply id of the most recent model call, correlating the certified projection
     * with its round.
     */
    String lastReplyId;

    /**
     * Whether this call exposes the synthetic structured-output tool: the fallback path of a
     * typed call, where that tool's call arguments are the final-answer candidate.
     */
    private boolean structuredOutputTool;

    /**
     * Marks this call as exposing the synthetic structured-output tool, whose lifecycle is then
     * kept off the public stream like any answer content.
     *
     * @param exposed whether the tool takes part in this call
     */
    void structuredOutputTool(boolean exposed) {
        this.structuredOutputTool = exposed;
    }

    /** Hard cap on honored retries per turn; the 11th veto fails closed. */
    private static final int RETRY_LIMIT = 10;

    /** Placeholder event emitted at the start of each final-answer consultation. */
    private static final String REVIEWING_EVENT = "final_answer.reviewing";

    /** Observation event name emitted per honored retry. */
    private static final String RETRY_EVENT = "final_answer.retry";

    /** Audit event name observed (journal only) per rejected candidate. */
    private static final String REJECTED_EVENT = "final_answer.rejected";

    /**
     * Creates the per-call engine.
     *
     * @param gates the frozen {@code ON_FINAL_ANSWER} chain in chain order; held by
     *     reference, never copied
     * @param execution the call's execution providing the engine's per-call services
     */
    FinalAnswerGateEngine(List<MiddlewareBase> gates, ReActAgent.CallExecution execution) {
        this.gates = gates;
        this.execution = execution;
    }

    /**
     * Returns whether any middleware participates at {@code ON_FINAL_ANSWER} for this
     * call — read from the engine's own chain reference, never cached.
     *
     * <p>Package-private: the agent's acting phase reads it to decide whether a
     * returnDirect-bound tool batch must withhold its content events (the batch's
     * outputs are final-answer candidates under certified delivery).
     */
    boolean active() {
        return !gates.isEmpty();
    }

    /**
     * Forwards one event to the public stream, withholding what certified delivery keeps off it
     * while the gate is active. Live answer content — the {@code TextBlock*} / {@code
     * ThinkingBlock*} lifecycle of every round — is dropped, not buffered: nothing can leak on
     * cancel or error, and no round (terminal or intermediate) is distinguishable at publish
     * time. On the fallback path of a typed call the synthetic structured-output tool is
     * internal: its call arguments are the candidate, so none of its tool events ship. Certified
     * content reaches the public stream only through the post-verdict projection ({@link
     * #project}), which publishes via the underlying {@code execution.publishEvent} directly,
     * not through this guard. {@code CustomEvent}s pass through: by convention the {@code
     * CUSTOM} channel carries narrative progress only, never answer content.
     *
     * @param event the event about to reach the public stream
     */
    void publishEvent(AgentEvent event) {
        if (active() && withheld(event)) {
            return;
        }
        execution.publishEvent(event);
    }

    /** What a gate-active call keeps off the public stream. */
    private boolean withheld(AgentEvent event) {
        return isLiveAnswerContent(event)
                || (structuredOutputTool
                        && ReActAgent.STRUCTURED_OUTPUT_TOOL_NAME.equals(toolCallName(event)));
    }

    /**
     * The tool call name a tool lifecycle event reports, or {@code null} for any other event.
     *
     * @param event the event to read
     */
    private static String toolCallName(AgentEvent event) {
        if (event instanceof ToolCallStartEvent toolCall) {
            return toolCall.getToolCallName();
        }
        if (event instanceof ToolCallDeltaEvent toolCall) {
            return toolCall.getToolCallName();
        }
        if (event instanceof ToolCallEndEvent toolCall) {
            return toolCall.getToolCallName();
        }
        if (event instanceof ToolResultStartEvent toolResult) {
            return toolResult.getToolCallName();
        }
        if (event instanceof ToolResultTextDeltaEvent toolResult) {
            return toolResult.getToolCallName();
        }
        if (event instanceof ToolResultDataDeltaEvent toolResult) {
            return toolResult.getToolCallName();
        }
        if (event instanceof ToolResultEndEvent toolResult) {
            return toolResult.getToolCallName();
        }
        if (event instanceof ToolProgressEvent progress) {
            return progress.getToolCallName();
        }
        return null;
    }

    /**
     * Returns whether the event is live answer content — a {@code TextBlock*} or
     * {@code ThinkingBlock*} lifecycle event — the kinds the public-stream guard
     * withholds while the gate is active.
     *
     * @param event the event to test
     */
    private static boolean isLiveAnswerContent(AgentEvent event) {
        return event instanceof DataBlockStartEvent
                || event instanceof DataBlockDeltaEvent
                || event instanceof DataBlockEndEvent
                || event instanceof TextBlockStartEvent
                || event instanceof TextBlockDeltaEvent
                || event instanceof TextBlockEndEvent
                || event instanceof ThinkingBlockStartEvent
                || event instanceof ThinkingBlockDeltaEvent
                || event instanceof ThinkingBlockEndEvent;
    }

    /** Records the reply id of the round's model call, from {@code modelCallStart}. */
    void recordReplyId(String replyId) {
        lastReplyId = replyId;
    }

    /**
     * Consults the gate chain about {@code candidate}. Gates run sequentially in chain order ({@code order()}
     * descending), each receiving the current working draft — {@code
     * accept(replacement)} feeds the replacement forward, even on a dead vetoed
     * round. Vetoes never short-circuit: every gate is consulted and all feedback
     * of the round is collected in chain order, so one round with multiple vetoes
     * counts as a single retry. A gate completing empty counts as a plain accept.
     * The fuse is checked only after the whole chain has been consulted: once
     * {@link #RETRY_LIMIT} retries are already honored, a vetoed round fails the
     * call closed (every gate still consulted; the rejected draft still reaches
     * the audit trail).
     */
    private Mono<FinalAnswerDecision> ask(Msg candidate, FinishReason finishReason) {
        if (!active()) {
            return Mono.just(FinalAnswerDecision.accept());
        }
        execution.publishEvent(new CustomEvent(REVIEWING_EVENT));
        return Mono.defer(
                        () ->
                                consult(
                                        0,
                                        candidate,
                                        false,
                                        new ArrayList<>(),
                                        candidate,
                                        finishReason))
                // Verdict boundary: an interrupt issued while a gate deliberated is honored before
                // anything is applied or ships.
                .flatMap(decision -> execution.checkInterrupted().thenReturn(decision));
    }

    /**
     * Consults gate {@code index} and recurses through the rest of the chain.
     *
     * @param working the working draft the next gate receives
     * @param vetoed whether an earlier gate already vetoed this round
     * @param feedback retry messages collected so far, in chain order
     * @param original the model's original draft; what a retry hands back to the model
     */
    private Mono<FinalAnswerDecision> consult(
            int index,
            Msg working,
            boolean vetoed,
            List<Msg> feedback,
            Msg original,
            FinishReason finishReason) {
        if (index >= gates.size()) {
            if (vetoed) {
                if (retriesHonored() >= RETRY_LIMIT) {
                    log.warn("Final-answer retry limit ({}) reached; failing closed", RETRY_LIMIT);
                    observeRejected(original, retriesHonored());
                    return Mono.error(
                            new IllegalStateException(
                                    "Final-answer retry limit ("
                                            + RETRY_LIMIT
                                            + ") exceeded; failing closed"));
                }
                return Mono.just(FinalAnswerDecision.retry(List.copyOf(feedback)));
            }
            return Mono.just(
                    working == original
                            ? FinalAnswerDecision.accept()
                            : FinalAnswerDecision.accept(working));
        }
        FinalAnswerInput input =
                new FinalAnswerInput(working, retriesHonored(), cumulativeUsage, finishReason);
        // Deferred, so a gate throwing before returning its Mono — a decision built with a
        // message of the wrong role does — fails inside this chain and is audited like any
        // other gate failure.
        return Mono.defer(() -> gates.get(index).onFinalAnswer(execution.rc, input))
                .onErrorResume(
                        error -> {
                            // A failing gate leaves the same audit trace as a veto or a
                            // tripped fuse: the candidate it was certifying.
                            observeRejected(original, retriesHonored());
                            return Mono.error(error);
                        })
                .defaultIfEmpty(FinalAnswerDecision.accept())
                .flatMap(
                        decision -> {
                            if (decision.isRetry()) {
                                feedback.addAll(decision.retryMessages());
                                return consult(
                                        index + 1, working, true, feedback, original, finishReason);
                            }
                            Msg next =
                                    decision.replacement() != null
                                            ? decision.replacement()
                                            : working;
                            return consult(
                                    index + 1, next, vetoed, feedback, original, finishReason);
                        });
    }

    /**
     * Applies the final-answer gate. On accept the chain's output, normalized for the exit by
     * {@code acceptTransform}, is written to memory, the pending retry transcript is cleared, and
     * the certified content is projected; on retry the rejected draft plus the merged feedback are
     * left pending on the state and reasoning re-enters with {@code ignoreMaxIters}. Gate errors
     * fail the call.
     *
     * @param candidate the final-answer candidate
     * @param iter the reasoning iteration the candidate came from; a retry re-enters at {@code
     *     iter + 1}
     * @param finishReason which exit produced the candidate
     * @param acceptTransform async transform of the accepted message; emits exactly one message
     * @param replyId reply id correlating the certified projection, or {@code null} for the
     *     current round's model-call reply id
     * @return the accepted (transformed, possibly replaced) message
     */
    Mono<Msg> gate(
            Msg candidate,
            int iter,
            FinishReason finishReason,
            Function<Msg, Mono<Msg>> acceptTransform,
            String replyId) {
        return gate(
                candidate,
                iter,
                finishReason,
                acceptTransform,
                replyId,
                marksGateErrors(finishReason));
    }

    /**
     * Same as {@link #gate(Msg, int, FinishReason, Function, String)}, with the gate-error
     * marking decided by the caller instead of the exit's default policy. A {@link GateError} is
     * what tells an exit's fallback — {@code handleSummaryError}, the native structured-output
     * fallback — to rethrow a gate failure instead of consuming it.
     *
     * @param candidate the final-answer candidate
     * @param iter the reasoning iteration the candidate came from
     * @param finishReason which exit produced the candidate
     * @param acceptTransform async transform of the accepted message; emits exactly one message
     * @param replyId reply id correlating the certified projection, or {@code null}
     * @param markGateErrors whether gate-raised failures are wrapped as {@link GateError} for the
     *     exit's error consumers
     * @return the accepted (transformed, possibly replaced) message
     */
    Mono<Msg> gate(
            Msg candidate,
            int iter,
            FinishReason finishReason,
            Function<Msg, Mono<Msg>> acceptTransform,
            String replyId,
            boolean markGateErrors) {
        return gate(candidate, iter, finishReason, acceptTransform, replyId, markGateErrors, null);
    }

    /**
     * Same as {@link #gate(Msg, int, FinishReason, Function, String, boolean)}, additionally
     * reporting each settled round to {@code reasoningApplied} — the landed message on accept,
     * {@code null} on retry — before anything follows from it (the certified projection, the
     * retry re-entry). Only the reasoning loop's own terminal exit reports: its rounds are model
     * decisions, and the report is what settles a resumed (handed-off) model call. {@code null}
     * disables the report.
     *
     * <p>A failing {@code acceptTransform} counts as a gate error when the accepted message is a
     * gate replacement — a replacement breaking the exit's contract fails closed. The model's own
     * candidate keeps the exit's error semantics, so an invalid model output may still fall back.
     */
    Mono<Msg> gate(
            Msg candidate,
            int iter,
            FinishReason finishReason,
            Function<Msg, Mono<Msg>> acceptTransform,
            String replyId,
            boolean markGateErrors,
            BiFunction<Integer, Msg, Mono<Void>> reasoningApplied) {
        return markedForExit(ask(candidate, finishReason), markGateErrors)
                .flatMap(
                        decision -> {
                            if (decision.isRetry()) {
                                return markedForExit(
                                        applyRetry(
                                                candidate,
                                                decision,
                                                iter,
                                                finishReason,
                                                reasoningApplied),
                                        markGateErrors);
                            }
                            boolean replaced = decision.replacement() != null;
                            return acceptTransform
                                    .apply(replaced ? decision.replacement() : candidate)
                                    .onErrorMap(
                                            error ->
                                                    replaced && markGateErrors
                                                            ? new GateError(error)
                                                            : error)
                                    .flatMap(
                                            result ->
                                                    markedForExit(
                                                            land(
                                                                    result,
                                                                    iter,
                                                                    finishReason,
                                                                    replyId,
                                                                    reasoningApplied),
                                                            markGateErrors));
                        });
    }

    /**
     * Lands an accepted message — the single accept landing of every exit: clears the
     * pending retry transcript it settles, writes the message to memory, reports the settled
     * round to the exit's bookkeeping, projects its certified content, and returns it.
     * The report sits between the two by design: the bookkeeping sees the message the
     * session keeps, and nothing ships ahead of it.
     *
     * @param result the transformed accepted message to land
     * @param iter the reasoning iteration the round came from
     * @param finishReason which exit produced the candidate
     * @param replyId reply id correlating the certified projection, or {@code null}
     * @param reasoningApplied the exit's round bookkeeping, or {@code null}
     * @return the landed message
     */
    private Mono<Msg> land(
            Msg result,
            int iter,
            FinishReason finishReason,
            String replyId,
            BiFunction<Integer, Msg, Mono<Void>> reasoningApplied) {
        return Mono.defer(
                () -> {
                    // The certified answer settles the retry it took: nothing of it stays
                    // pending, and what was delivered is what the session keeps.
                    execution.state.setFinalAnswerRetry(null);
                    execution.state.contextMutable().add(result);
                    // Chained, not thenReturn: the projection must wait for the report.
                    return roundApplied(reasoningApplied, iter, result)
                            .then(
                                    Mono.fromCallable(
                                            () -> projectLanded(result, finishReason, replyId)));
                });
    }

    /**
     * Projects a memorized message's certified content and returns it.
     *
     * @param result the memorized accepted message
     * @param finishReason which exit produced the candidate
     * @param replyId reply id correlating the certified projection, or {@code null}
     * @return the landed message
     */
    private Msg projectLanded(Msg result, FinishReason finishReason, String replyId) {
        if (finishReason == FinishReason.RETURN_DIRECT) {
            // returnDirect closing text never streamed live: always project
            // post-gate, keeping the audit marker.
            project(
                    result,
                    replyId,
                    Map.of(
                            AgentEvent.METADATA_GENERATE_REASON,
                            GenerateReason.TOOL_RETURN_DIRECT.name()));
        } else if (active()) {
            // Real-time text was withheld by the guard: project the certified
            // content. Unactivated agents already streamed it — projecting again
            // would duplicate.
            project(result, lastReplyId, null);
        }
        return result;
    }

    /**
     * Returns whether gate-raised errors at this exit are marked as {@link GateError} by default.
     * Only the {@code MAX_ITERATIONS} exit has a fallback that would otherwise consume them into
     * an error summary; the exits in a native structured call mark explicitly instead.
     */
    private static boolean marksGateErrors(FinishReason finishReason) {
        return finishReason == FinishReason.MAX_ITERATIONS;
    }

    /** Marks a gate-owned stage's errors when the exit requires it. */
    private static <T> Mono<T> markedForExit(Mono<T> stage, boolean markGateErrors) {
        return markGateErrors ? stage.onErrorMap(FinalAnswerGateEngine::markGateError) : stage;
    }

    /**
     * Applies a retry decision: emits the observation event, audits the rejected draft, leaves it
     * — never a gate's rewrite — plus the merged feedback pending on the state, reports the
     * settled round, and re-enters reasoning. The transcript is execution state, not
     * conversation: every model request of the retry carries it, the context never does.
     */
    private Mono<Msg> applyRetry(
            Msg candidate,
            FinalAnswerDecision decision,
            int iter,
            FinishReason finishReason,
            BiFunction<Integer, Msg, Mono<Void>> reasoningApplied) {
        int retry = retriesHonored() + 1;
        log.info(
                "Final answer rejected by gate middleware (retry {}, finishReason={})",
                retry,
                finishReason);
        execution.publishEvent(
                new CustomEvent(
                        RETRY_EVENT,
                        Map.of("retryCount", retry, "finishReason", finishReason.name())));
        observeRejected(candidate, retry);
        execution.state.setFinalAnswerRetry(pendingTranscript(candidate, decision));
        return roundApplied(reasoningApplied, iter, null)
                .then(execution.retryFromReasoning(iter + 1));
    }

    /**
     * Returns the retries the turn already cost: one transcript round per honored veto, across
     * every call that went on with the turn. A resumed call continues the count, so the fuse
     * cannot be outwaited by handing work off, and the retry count a gate sees stays meaningful.
     */
    private int retriesHonored() {
        List<Msg> pending = execution.state.getFinalAnswerRetry();
        return pending == null
                ? 0
                : (int)
                        pending.stream()
                                .filter(message -> message.getRole() == MsgRole.ASSISTANT)
                                .count();
    }

    /**
     * Returns the transcript this veto leaves pending: the rounds already pending, then this
     * round's rejected draft and its merged feedback (chain order). A round without feedback
     * carries a bare rejection notice, so every retry request still ends with a user turn.
     */
    private List<Msg> pendingTranscript(Msg candidate, FinalAnswerDecision decision) {
        List<Msg> transcript = new ArrayList<>();
        List<Msg> pending = execution.state.getFinalAnswerRetry();
        if (pending != null) {
            transcript.addAll(pending);
        }
        transcript.add(rejectedDraft(candidate));
        List<Msg> feedback = decision.retryMessages();
        if (feedback.isEmpty()) {
            transcript.add(
                    injectedFeedback(
                            Msg.builder()
                                    .role(MsgRole.USER)
                                    .name("system")
                                    .textContent(
                                            "<system-reminder>\n"
                                                    + "Your previous answer was rejected by"
                                                    + " the final-answer gate and was not"
                                                    + " delivered. Answer the user's request"
                                                    + " again.\n"
                                                    + "</system-reminder>")
                                    .build()));
        } else {
            feedback.forEach(message -> transcript.add(injectedFeedback(message)));
        }
        return List.copyOf(transcript);
    }

    /**
     * Returns {@code candidate} as the request carries it while the retry is pending. A
     * returnDirect closing message also loses the exit's marks — rejected, it is no longer a
     * delivered tool result.
     *
     * @param candidate the rejected final-answer candidate
     * @return a request-only copy of the candidate
     */
    private static Msg rejectedDraft(Msg candidate) {
        Map<String, Object> metadata = new HashMap<>(candidate.getMetadata());
        metadata.remove(MessageMetadataKeys.TOOL_RETURN_DIRECT);
        metadata.remove(Msg.METADATA_GENERATE_REASON);
        return requestOnly(candidate, metadata);
    }

    /**
     * Returns {@code feedback} as the request carries it while the retry is pending: the
     * framework writes it into the request, not the user.
     *
     * @param feedback a message the gate injected behind the rejected draft
     * @return a request-only copy of the feedback
     */
    private static Msg injectedFeedback(Msg feedback) {
        return requestOnly(feedback, new HashMap<>(feedback.getMetadata()));
    }

    /**
     * Returns {@code message} with {@code metadata} and the synthetic mark: like every
     * framework reminder, the transcript belongs to the request alone, never to the
     * conversation, and consumers that separate the two read the mark.
     *
     * @param message the message to copy
     * @param metadata the copy's metadata
     * @return the request-only copy
     */
    private static Msg requestOnly(Msg message, Map<String, Object> metadata) {
        metadata.put(Msg.METADATA_SYNTHETIC, true);
        return message.withMetadata(metadata);
    }

    /**
     * Reports a settled round to the exit's bookkeeping, deferred to subscription.
     *
     * @param reasoningApplied the exit's round bookkeeping, or {@code null}
     * @param iter the reasoning iteration the round came from
     * @param answer the landed message on accept, {@code null} on retry
     * @return the report's completion
     */
    private static Mono<Void> roundApplied(
            BiFunction<Integer, Msg, Mono<Void>> reasoningApplied, int iter, Msg answer) {
        return Mono.defer(
                () ->
                        reasoningApplied == null
                                ? Mono.empty()
                                : reasoningApplied.apply(iter, answer));
    }

    /**
     * Audits a rejected candidate to the journal only — the public stream and telemetry payloads
     * never carry it.
     *
     * @param candidate the rejected final-answer candidate
     * @param retry the turn's retry it belongs to: the one just honored, or the one a tripped fuse
     *     or failing gate cut short
     */
    private void observeRejected(Msg candidate, int retry) {
        InvocationRecorder recorder = InvocationRecorder.from(execution.rc);
        if (recorder == null) {
            return;
        }
        String text = candidate.getTextContent();
        recorder.observe(
                new CustomEvent(
                        REJECTED_EVENT,
                        Map.of("retryCount", retry, "text", text == null ? "" : text)));
    }

    /**
     * Projects the certified message's content — thinking blocks first, then
     * text blocks, each as a complete block lifecycle — into the public stream,
     * so clients assemble the answer exactly as they do a live stream. Published
     * via the underlying {@code execution.publishEvent} directly, bypassing the
     * public guard: the projection is the certified content itself, never a replay
     * of candidate deltas. Non-text blocks emit nothing and keep travelling via the
     * {@code AgentResultEvent}.
     *
     * @param certified the accepted message whose content is projected
     * @param replyId reply id correlating the projection with its round
     * @param deltaMetadata metadata attached to the projected deltas, or {@code null}
     */
    private void project(Msg certified, String replyId, Map<String, Object> deltaMetadata) {
        String effectiveReplyId =
                replyId == null || replyId.isEmpty()
                        ? UUID.randomUUID().toString().replace("-", "")
                        : replyId;
        for (ThinkingBlock block : certified.getContentBlocks(ThinkingBlock.class)) {
            String blockId = UUID.randomUUID().toString().replace("-", "");
            execution.publishEvent(new ThinkingBlockStartEvent(effectiveReplyId, blockId));
            ThinkingBlockDeltaEvent delta =
                    new ThinkingBlockDeltaEvent(effectiveReplyId, blockId, block.getThinking());
            if (deltaMetadata != null) {
                delta.withMetadata(deltaMetadata);
            }
            execution.publishEvent(delta);
            execution.publishEvent(new ThinkingBlockEndEvent(effectiveReplyId, blockId));
        }
        for (TextBlock block : certified.getContentBlocks(TextBlock.class)) {
            String blockId = UUID.randomUUID().toString().replace("-", "");
            execution.publishEvent(new TextBlockStartEvent(effectiveReplyId, blockId));
            TextBlockDeltaEvent delta =
                    new TextBlockDeltaEvent(effectiveReplyId, blockId, block.getText());
            if (deltaMetadata != null) {
                delta.withMetadata(deltaMetadata);
            }
            execution.publishEvent(delta);
            execution.publishEvent(new TextBlockEndEvent(effectiveReplyId, blockId));
        }
        for (DataBlock block : certified.getContentBlocks(DataBlock.class)) {
            if (block.getSource() instanceof Base64Source source) {
                String id = block.getId();
                execution.publishEvent(
                        new DataBlockStartEvent(effectiveReplyId, id, source.getMediaType()));
                DataBlockDeltaEvent delta =
                        new DataBlockDeltaEvent(effectiveReplyId, id, source.getData());
                if (deltaMetadata != null) delta.withMetadata(deltaMetadata);
                execution.publishEvent(delta);
                execution.publishEvent(new DataBlockEndEvent(effectiveReplyId, id));
            }
        }
    }

    /**
     * Sums one reasoning round's usage into the per-call cumulative gate usage.
     *
     * @param roundUsage the round's usage; {@code null} is ignored
     */
    void accumulateUsage(ChatUsage roundUsage) {
        if (roundUsage != null) {
            cumulativeUsage = plusUsage(cumulativeUsage, roundUsage);
        }
    }

    /**
     * Returns the sum of two usages.
     *
     * @param total the accumulated usage so far; {@code null} yields {@code addend}
     * @param addend the usage to add
     * @return a new usage with all token counts and time summed
     */
    private static ChatUsage plusUsage(ChatUsage total, ChatUsage addend) {
        if (total == null) {
            return addend;
        }
        return ChatUsage.builder()
                .inputTokens(total.getInputTokens() + addend.getInputTokens())
                .outputTokens(total.getOutputTokens() + addend.getOutputTokens())
                .cachedTokens(total.getCachedTokens() + addend.getCachedTokens())
                .cacheCreationTokens(
                        total.getCacheCreationTokens() + addend.getCacheCreationTokens())
                .reasoningTokens(total.getReasoningTokens() + addend.getReasoningTokens())
                .toolUsePromptTokens(
                        total.getToolUsePromptTokens() + addend.getToolUsePromptTokens())
                .time(total.getTime() + addend.getTime())
                .build();
    }

    /**
     * Marks a failure as raised by the gate (consultation, retry re-entry, or a gate
     * replacement's failed transform). An exit's fallback rethrows a marked failure instead of
     * consuming it into its own outcome. Idempotent.
     *
     * @param error the error to mark
     * @return the same error when already marked, otherwise the wrapped error
     */
    private static Throwable markGateError(Throwable error) {
        return error instanceof GateError ? error : new GateError(error);
    }

    /** Wraps a failure the gate raised, for the exit's fallback to rethrow rather than consume. */
    static final class GateError extends RuntimeException {
        /** Wraps the gate-raised cause. */
        GateError(Throwable cause) {
            super(cause);
        }
    }
}
