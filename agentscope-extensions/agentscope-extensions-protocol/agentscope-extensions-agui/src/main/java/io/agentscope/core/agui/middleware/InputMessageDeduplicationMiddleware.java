/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.core.agui.middleware;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.RequestStopEvent;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.AudioBlock;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.FileIdSource;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.Source;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolCallState;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.message.VideoBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.tool.ToolResultMessageBuilder;
import io.agentscope.core.util.MessageUtils;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;

/**
 * Hands an agent only the messages of a resent conversation that it does not hold yet, for a
 * front end that resends the whole conversation on every run. Input that repeats nothing of the
 * conversation is not cut. Register it only on an agent that keeps its conversation across calls:
 * on any other agent the front end's messages are the only copy. The middleware runs in
 * {@link #onAgentStateReady} and replaces the input in place; {@link InputDelta} has the rules.
 * A new user message cancels the calls still waiting for a result only on an agent that has
 * {@code enablePendingToolRecovery} enabled; without it the run fails and they keep waiting. A
 * replay that leaves nothing while the agent waits for a tool result ends the call as a
 * suspension that names the waiting calls; {@link #onActing} and {@link #onAgent} make it so.
 *
 * <pre>{@code
 * ReActAgent agent = ReActAgent.builder()
 *         // ...
 *         .middleware(new InputMessageDeduplicationMiddleware())
 *         .build();
 * }</pre>
 */
public class InputMessageDeduplicationMiddleware implements MiddlewareBase {

    /** The key under which the harness marks a message it adds under the user's role. */
    private static final String HARNESS_SYNTHETIC_KEY = "synthetic";

    /**
     * The mark of a call whose input was a replay that left the agent waiting for a tool result. It
     * is kept on the {@link RuntimeContext} of that call, where {@link #onActing} reads it.
     */
    private record StillWaiting() {}

    /**
     * Runs before default-order business middlewares, so they observe the deduplicated input.
     * Middleware that rewrites the input should use a lower {@code order()}. Around acting and
     * around the call it runs before them too, so that a replay ends before another middleware
     * sees a tool call.
     */
    static final int ORDER = 1000;

    private static final Logger LOGGER =
            LoggerFactory.getLogger(InputMessageDeduplicationMiddleware.class);

    @Override
    public Set<ExtensionPoint> activePoints() {
        return EnumSet.of(
                ExtensionPoint.ON_AGENT,
                ExtensionPoint.ON_AGENT_STATE_READY,
                ExtensionPoint.ON_ACTING);
    }

    @Override
    public int order() {
        return ORDER;
    }

    /**
     * Replaces {@code inputMessages} in place with the messages the agent does not hold yet, and
     * marks the call when a replay leaves nothing while the agent waits for a result. The input is
     * left alone when the conversation or the input is empty. The state is not modified.
     */
    @Override
    public void onAgentStateReady(
            Agent agent, RuntimeContext ctx, AgentState state, List<Msg> inputMessages) {
        ctx.put(StillWaiting.class, null);
        List<Msg> conversation = state.getContext();
        if (conversation == null
                || conversation.isEmpty()
                || inputMessages == null
                || inputMessages.isEmpty()) {
            return;
        }
        InputDelta.Result delta =
                InputDelta.extract(
                        conversation,
                        inputMessages,
                        agent == null ? null : agent.getName(),
                        recoversPendingCalls(agent));
        LOGGER.debug(
                "input message dedup: {} incoming messages, {} handed to the agent (session {})",
                inputMessages.size(),
                delta.messages().size(),
                ctx.getSessionId());
        inputMessages.clear();
        inputMessages.addAll(delta.messages());
        ctx.put(StillWaiting.class, delta.leftWaiting().isEmpty() ? null : new StillWaiting());
    }

    /**
     * Puts into the result of such a replay the calls the agent keeps waiting for. The result is
     * told by its shape and the calls are taken from the call's state, not from the mark: with a
     * thread journal the agent hands this hook another copy of the context.
     */
    @Override
    public Flux<AgentEvent> onAgent(
            Agent agent,
            RuntimeContext ctx,
            AgentInput input,
            Function<AgentInput, Flux<AgentEvent>> next) {
        return next.apply(input)
                .map(
                        event ->
                                event instanceof AgentResultEvent result
                                                && isEmptySuspension(result.getResult())
                                        ? new AgentResultEvent(
                                                suspended(agent.getName(), waitingCalls(ctx)))
                                        : event);
    }

    /** Ends the acting phase of such a replay without handing the agent a tool call. */
    @Override
    public Flux<AgentEvent> onActing(
            Agent agent,
            RuntimeContext ctx,
            ActingInput input,
            Function<ActingInput, Flux<AgentEvent>> next) {
        StillWaiting waiting = ctx.get(StillWaiting.class);
        return waiting == null
                ? next.apply(input)
                : Flux.just(
                        new RequestStopEvent(
                                "The input repeats what the agent holds",
                                GenerateReason.TOOL_SUSPENDED));
    }

    /** The calls of the call's conversation that still wait for their result. */
    private static List<ToolUseBlock> waitingCalls(RuntimeContext ctx) {
        AgentState state = ctx.getAgentState();
        List<Msg> conversation =
                state == null || state.getContext() == null ? List.of() : state.getContext();
        return InputDelta.pendingCalls(conversation, MessageUtils.pendingToolUseIds(conversation));
    }

    /** Tells whether the message is the suspension without calls that acting ends a replay with. */
    private static boolean isEmptySuspension(Msg message) {
        return message != null
                && message.getGenerateReason() == GenerateReason.TOOL_SUSPENDED
                && message.getContent().isEmpty();
    }

    /** A reply that holds the calls, each with the marker of its suspended result. */
    private static Msg suspended(String agentName, List<ToolUseBlock> calls) {
        List<ContentBlock> content = new ArrayList<>();
        for (ToolUseBlock call : calls) {
            content.add(call);
            content.add(ToolResultBlock.suspended(call));
        }
        return AssistantMessage.builder()
                .name(agentName)
                .content(content)
                .generateReason(GenerateReason.TOOL_SUSPENDED)
                .build();
    }

    /**
     * Tells whether the agent closes a call that a new message leaves without its result, which is
     * what its builder's {@code enablePendingToolRecovery} turns on. The middleware cancels a
     * waiting call only then.
     */
    private static boolean recoversPendingCalls(Agent agent) {
        return agent instanceof ReActAgent reactAgent && reactAgent.isPendingToolRecoveryEnabled();
    }

    /**
     * The part of a resent conversation that is new to the agent.
     *
     * <p>The newest conversation message the input repeats is the anchor: what follows its
     * counterpart is new, what lies in front of it is left out. Of the conversation, the newest 16
     * messages a client can show are examined, and up to 256 it cannot show. What makes a message
     * repeat another is in {@link MessageFingerprint}; a repetition is a resend when it is the
     * first input message behind resent reasoning, when no message of the client follows the
     * anchor, or when the pairs in front of it line up. The text of a user message alone is not
     * enough: under another id it also takes a pair that repeats a reply or tool call, and no user
     * message under its own id.
     *
     * <p>Also left out: resent reasoning, tool results the agent is not waiting for, and, at the
     * head of what follows the anchor, user messages that copy in order the messages the framework
     * added behind it, which only a transcript rebuilt from the conversation holds. A copy has the
     * stored message's text and its other content blocks. Nothing is left out that way without an
     * anchor, and a user message with the same text but other content, or one that does not stand
     * there, is new input. While the agent waits, the results it waits for and the answer to a
     * needing approval reach it wherever the client put them. A new user message then cancels
     * every call still without a result, so that the agent goes on, but only on an agent with
     * pending-tool recovery turned on; otherwise the agent refuses the message and the calls keep
     * waiting. A call that needs approval is never cancelled.
     *
     * <p>When nothing reaches the agent while it waits for a result, the call ends as a suspension
     * that names the waiting calls, and they are not requested again until their results arrive.
     * A call without any input is not a replay: the agent resumes the calls then.
     *
     * <p>When nothing new is left and the agent waits for no result, the last user message is
     * handed over again for the agent to answer, whether the input ends with that question, as
     * when a front end regenerates, or with the reply to it, as when a completed run is retried.
     * The agent then answers a second time, unless the conversation ends with the question
     * unanswered.
     */
    static final class InputDelta {

        /** How many conversation messages a client can show are examined, counted from the end. */
        private static final int SHOWN_WINDOW = 16;

        /** How many conversation messages a client cannot show are examined at most. */
        private static final int HIDDEN_LIMIT = 256;

        /** How many pairs in front of a counterpart are compared when it has to line up. */
        private static final int ALIGNMENT_LIMIT = 8;

        /** Collapses the whitespace of a text, so that a re-indented copy still compares equal. */
        private static final Pattern WHITESPACE = Pattern.compile("\\s+");

        /** The output of a cancelled result. */
        private static final String CANCELLED =
                "The call was cancelled: the user sent a new message before the result arrived.";

        /**
         * The messages that reach the agent, whether the input repeated the conversation, and the
         * calls a replay leaves the agent waiting for: none unless nothing reaches the agent while
         * a call waits for its result and not for approval.
         */
        record Result(List<Msg> messages, boolean overlapFound, List<ToolUseBlock> leftWaiting) {}

        private InputDelta() {}

        /** Same as {@link #extract(List, List, String, boolean)} under no agent's name and on an
         * agent that does not recover pending calls. */
        static Result extract(List<Msg> conversation, List<Msg> input) {
            return extract(conversation, input, null, false);
        }

        /**
         * Returns what reaches the agent. Cancelled tool results carry {@code agentName}, and are
         * added only when the agent {@code recoversPendingCalls}.
         */
        static Result extract(
                List<Msg> conversation,
                List<Msg> input,
                String agentName,
                boolean recoversPendingCalls) {
            if (conversation == null
                    || conversation.isEmpty()
                    || input == null
                    || input.isEmpty()) {
                return new Result(copy(input), false, List.of());
            }
            List<MessageFingerprint> context =
                    fingerprints(conversation, repeatedIds(conversation));
            List<MessageFingerprint> resend = fingerprints(input, Set.of());
            Set<String> pending = MessageUtils.pendingToolUseIds(conversation);
            List<ToolUseBlock> calls = pendingCalls(conversation, pending);
            boolean waiting = !pending.isEmpty();
            boolean asking =
                    calls.stream().anyMatch(call -> call.getState() == ToolCallState.ASKING);
            int[] anchor = locateAnchor(context, resend);

            int tailFrom = anchor == null ? 0 : anchor[1] + 1;
            List<Msg> delta =
                    withoutFrameworkCopies(
                            withoutResentReasoning(input.subList(tailFrom, input.size())),
                            conversation,
                            context,
                            anchor);
            if (waiting) {
                delta.addAll(0, awaitedInFront(input, anchor, pending, asking));
            }
            delta = withoutReplayedToolBlocks(delta, context, pending);
            if (waiting && recoversPendingCalls) {
                delta = withCancelledCalls(delta, calls, asking, agentName);
            }
            if (anchor != null && delta.isEmpty() && !waiting && agentWroteLast(conversation)) {
                restoreLastUserPrompt(conversation, delta);
            }
            boolean leftWaiting = waiting && !asking && delta.isEmpty();
            return new Result(delta, anchor != null, leftWaiting ? calls : List.of());
        }

        /** What the agent waits for in the cut-off part of the input, where a client may send a
         * result or an approval. */
        private static List<Msg> awaitedInFront(
                List<Msg> input, int[] anchor, Set<String> pending, boolean asking) {
            List<Msg> awaited = new ArrayList<>();
            if (anchor == null) {
                return awaited;
            }
            for (int i = 0; i <= anchor[1]; i++) {
                Msg message = input.get(i);
                if (message != null
                        && (deliversAwaitedResult(message, pending)
                                || asking && isConfirmation(message))) {
                    awaited.add(message);
                }
            }
            return awaited;
        }

        /** Tells whether the message is a tool message that delivers a result the agent awaits. */
        private static boolean deliversAwaitedResult(Msg message, Set<String> pending) {
            if (message.getRole() != MsgRole.TOOL) {
                return false;
            }
            for (ToolResultBlock result : message.getContentBlocks(ToolResultBlock.class)) {
                if (pending.contains(result.getId())) {
                    return true;
                }
            }
            return false;
        }

        /** Tells whether the message carries the answer to a call that needs approval. */
        private static boolean isConfirmation(Msg message) {
            return message.getMetadata().containsKey(Msg.METADATA_CONFIRM_RESULTS);
        }

        /** The newest conversation message the input repeats as a resend, as conversation index
         * and input index of its counterpart, or {@code null}. */
        private static int[] locateAnchor(
                List<MessageFingerprint> context, List<MessageFingerprint> resend) {
            int[] shownBefore = shownBefore(context);
            int shown = 0;
            int hidden = 0;
            for (int k = context.size() - 1;
                    k >= 0 && shown < SHOWN_WINDOW && hidden < HIDDEN_LIMIT;
                    k--) {
                MessageFingerprint anchor = context.get(k);
                if (anchor == null || anchor.delivery()) {
                    continue;
                }
                if (anchor.clientCanShow()) {
                    shown++;
                } else {
                    hidden++;
                }
                int counterpart = lastCounterpart(anchor, k, context, resend, shownBefore);
                if (counterpart >= 0) {
                    return new int[] {k, counterpart};
                }
            }
            return null;
        }

        /** The input index of the last input message that repeats the anchor as a resend, or
         * {@code -1}. */
        private static int lastCounterpart(
                MessageFingerprint anchor,
                int k,
                List<MessageFingerprint> context,
                List<MessageFingerprint> resend,
                int[] shownBefore) {
            // Looked up when the first repetition is found: most anchors have none.
            boolean lastOfTheClientLookedUp = false;
            boolean lastOfTheClient = false;
            for (int i = resend.size() - 1; i >= 0; i--) {
                MessageFingerprint candidate = resend.get(i);
                if (candidate == null || candidate.delivery()) {
                    continue;
                }
                Match match = anchor.repeats(candidate);
                if (match == Match.NONE) {
                    continue;
                }
                if (!lastOfTheClientLookedUp) {
                    lastOfTheClientLookedUp = true;
                    lastOfTheClient = noClientMessageFollows(k, context);
                }
                // Resent reasoning in front of a counterpart is no pair, so a counterpart that
                // follows nothing but reasoning stands first, like the one at index 0.
                if (match == Match.SURE && (precedingMessage(resend, i) < 0 || lastOfTheClient)) {
                    return i;
                }
                if (linesUp(match, k, i, context, resend, shownBefore)) {
                    return i;
                }
            }
            return -1;
        }

        /**
         * Tells whether the input in front of the counterpart repeats the conversation in front of
         * the anchor, pair by pair. A weak repetition also needs a repeated reply or tool call
         * among the pairs and no user message under its own id, which shows that the client keeps
         * its ids.
         */
        private static boolean linesUp(
                Match match,
                int k,
                int candidate,
                List<MessageFingerprint> context,
                List<MessageFingerprint> resend,
                int[] shownBefore) {
            int q = k - 1;
            int j = precedingMessage(resend, candidate);
            boolean replyOrCallInFront = false;
            boolean idKeptInFront = false;
            for (int pairs = 0; q >= 0 && j >= 0 && pairs < ALIGNMENT_LIMIT; pairs++) {
                MessageFingerprint inFrontOf = context.get(q);
                Match inFront =
                        inFrontOf == null ? Match.NONE : repeatsInFront(inFrontOf, resend.get(j));
                // A message the framework added, or a tool result the client left out: not a pair.
                if (inFrontOf == null || (inFront == Match.NONE && inFrontOf.delivery())) {
                    q--;
                    pairs--;
                    continue;
                }
                if (inFront == Match.NONE) {
                    if (inFrontOf.clientCanShow()) {
                        return false;
                    }
                    // The client cannot show the conversation message, so it may have left it
                    // out: go on with the next one it can show.
                    q = shownBefore[q];
                    pairs--;
                    continue;
                }
                if (match == Match.SURE) {
                    return true;
                }
                if (inFront == Match.SURE) {
                    if (inFrontOf.role() == MsgRole.USER) {
                        idKeptInFront = true;
                    } else {
                        replyOrCallInFront = true;
                    }
                }
                q--;
                j = precedingMessage(resend, j);
            }
            return replyOrCallInFront && !idKeptInFront;
        }

        /** A tool result is repeated only by an input message that delivers it. */
        private static Match repeatsInFront(
                MessageFingerprint inFrontOf, MessageFingerprint inFront) {
            return inFrontOf.delivery()
                    ? inFrontOf.repeatsResult(inFront)
                    : inFrontOf.repeats(inFront);
        }

        /** For every conversation index, the nearest index before it that a client can show. */
        private static int[] shownBefore(List<MessageFingerprint> context) {
            int[] shownBefore = new int[context.size()];
            int last = -1;
            for (int p = 0; p < context.size(); p++) {
                shownBefore[p] = last;
                MessageFingerprint fingerprint = context.get(p);
                if (fingerprint != null && fingerprint.clientCanShow()) {
                    last = p;
                }
            }
            return shownBefore;
        }

        /** The nearest input index before {@code at} that can line up; reasoning is skipped. */
        private static int precedingMessage(List<MessageFingerprint> resend, int at) {
            for (int p = at - 1; p >= 0; p--) {
                MessageFingerprint earlier = resend.get(p);
                if (earlier != null && !earlier.resentReasoning()) {
                    return p;
                }
            }
            return -1;
        }

        /** Tells whether no message of the client follows the conversation message. */
        private static boolean noClientMessageFollows(int k, List<MessageFingerprint> context) {
            for (int p = k + 1; p < context.size(); p++) {
                MessageFingerprint later = context.get(p);
                if (later != null && later.role() == MsgRole.USER) {
                    return false;
                }
            }
            return true;
        }

        /** Returns the delta without the reasoning a client can only have resent. */
        private static List<Msg> withoutResentReasoning(List<Msg> delta) {
            List<Msg> kept = new ArrayList<>(delta.size());
            for (Msg message : delta) {
                if (message == null
                        || message.getRole() != MsgRole.ASSISTANT
                        || !isReasoningOnly(message.getContent())) {
                    kept.add(message);
                }
            }
            return kept;
        }

        /**
         * Returns the delta without the user messages at its head that copy, in order, the messages
         * the framework added behind the anchor, as {@link InputDelta} tells. A copy has the stored
         * message's text and its other content blocks. The results and approvals a client puts at
         * the head stay.
         */
        private static List<Msg> withoutFrameworkCopies(
                List<Msg> delta,
                List<Msg> conversation,
                List<MessageFingerprint> context,
                int[] anchor) {
            List<Msg> added = new ArrayList<>();
            for (int k = anchor == null ? conversation.size() : anchor[0] + 1;
                    k < conversation.size();
                    k++) {
                Msg message = conversation.get(k);
                String text = message == null ? "" : collapse(message.getTextContent());
                if (context.get(k) == null && !text.isEmpty()) {
                    added.add(message);
                }
            }
            List<Msg> kept = new ArrayList<>(delta.size());
            boolean atHead = true;
            int copied = 0;
            for (Msg message : delta) {
                boolean entry = isResumeEntry(message);
                boolean copy =
                        atHead
                                && !entry
                                && copied < added.size()
                                && isCopyOf(message, added.get(copied));
                if (copy) {
                    copied++;
                } else {
                    atHead = atHead && entry;
                    kept.add(message);
                }
            }
            return kept;
        }

        /**
         * Tells whether the message is a user message with the stored message's text, up to
         * whitespace and to how it is split into blocks, and its other content blocks.
         */
        private static boolean isCopyOf(Msg candidate, Msg stored) {
            return candidate != null
                    && candidate.getRole() == MsgRole.USER
                    && collapse(candidate.getTextContent())
                            .equals(collapse(stored.getTextContent()))
                    && sameBlocks(withoutText(candidate), withoutText(stored));
        }

        /** The content blocks of the message that are not text. */
        private static List<ContentBlock> withoutText(Msg message) {
            return message.getContent().stream()
                    .filter(block -> block != null && !(block instanceof TextBlock))
                    .toList();
        }

        /** Tells whether the blocks match in number and content, one pair at a time. */
        private static boolean sameBlocks(List<ContentBlock> mine, List<ContentBlock> theirs) {
            if (mine.size() != theirs.size()) {
                return false;
            }
            for (int i = 0; i < mine.size(); i++) {
                if (!sameBlock(mine.get(i), theirs.get(i))) {
                    return false;
                }
            }
            return true;
        }

        /**
         * Tells whether two blocks of one kind hold the same content: a picture, a document, a
         * sound, a video or a data block by what it holds, any other block by equality.
         */
        private static boolean sameBlock(ContentBlock mine, ContentBlock theirs) {
            if (mine.getClass() != theirs.getClass()) {
                return false;
            }
            Source source = MessageFingerprint.sourceOf(mine);
            Source other = MessageFingerprint.sourceOf(theirs);
            return source == null || other == null
                    ? mine.equals(theirs)
                    : MessageFingerprint.identity(source, other)
                            == MessageFingerprint.AttachmentMatch.SAME;
        }

        /** Tells whether the message is a tool result or an approval sent to resume the agent. */
        private static boolean isResumeEntry(Msg message) {
            return message != null
                    && (message.getRole() == MsgRole.TOOL || isConfirmation(message));
        }

        /** A client can resend a tool call after the matched text in a separate message. */
        private static List<Msg> withoutReplayedToolBlocks(
                List<Msg> delta, List<MessageFingerprint> context, Set<String> pending) {
            Set<String> knownCalls = new HashSet<>();
            for (MessageFingerprint message : context) {
                if (message != null) {
                    knownCalls.addAll(message.toolCallIds());
                }
            }
            List<Msg> kept = new ArrayList<>(delta.size());
            for (Msg message : delta) {
                if (message == null) {
                    kept.add(message);
                    continue;
                }
                List<ContentBlock> remaining = new ArrayList<>(message.getContent());
                boolean removed =
                        remaining.removeIf(
                                block -> {
                                    if (block instanceof ToolUseBlock call) {
                                        return knownCalls.contains(call.getId());
                                    }
                                    return block instanceof ToolResultBlock result
                                            && (result.getId() == null
                                                    || !pending.contains(result.getId()));
                                });
                if (!removed) {
                    kept.add(message);
                } else if (!remaining.isEmpty()) {
                    kept.add(message.withContent(List.copyOf(remaining)));
                }
            }
            return kept;
        }

        /**
         * With a new user message the client moved on: every call still without a result gets a
         * cancelled result, and the results are put in front of the other messages so that they
         * follow the tool call. Nothing is added while a call needs the user's approval.
         */
        private static List<Msg> withCancelledCalls(
                List<Msg> delta, List<ToolUseBlock> calls, boolean asking, String agentName) {
            if (asking || !carriesUserMessage(delta)) {
                return delta;
            }
            Set<String> answered = new HashSet<>();
            List<Msg> delivered = new ArrayList<>();
            for (Msg message : delta) {
                if (message == null) {
                    continue;
                }
                List<ToolResultBlock> results = message.getContentBlocks(ToolResultBlock.class);
                if (!results.isEmpty()) {
                    delivered.add(message);
                }
                for (ToolResultBlock result : results) {
                    answered.add(result.getId());
                }
            }
            List<Msg> cancelled = new ArrayList<>();
            for (ToolUseBlock call : calls) {
                if (!answered.contains(call.getId())) {
                    cancelled.add(cancelledResult(call, agentName));
                }
            }
            if (cancelled.isEmpty()) {
                return delta;
            }
            List<Msg> completed = new ArrayList<>(delivered);
            completed.addAll(cancelled);
            for (Msg message : delta) {
                if (message == null || !message.hasContentBlocks(ToolResultBlock.class)) {
                    completed.add(message);
                }
            }
            return completed;
        }

        /** Returns the calls the agent waits for the result of. */
        private static List<ToolUseBlock> pendingCalls(
                List<Msg> conversation, Set<String> pending) {
            return conversation.stream()
                    .filter(Objects::nonNull)
                    .flatMap(message -> message.getContentBlocks(ToolUseBlock.class).stream())
                    .filter(call -> pending.contains(call.getId()))
                    .toList();
        }

        /** Tells whether the delta carries a message the user wrote. */
        private static boolean carriesUserMessage(List<Msg> delta) {
            for (Msg message : delta) {
                if (message != null && message.getRole() == MsgRole.USER && !isSynthetic(message)) {
                    return true;
                }
            }
            return false;
        }

        /** The result that stands in for the result of a call that never came. */
        private static Msg cancelledResult(ToolUseBlock call, String agentName) {
            return ToolResultMessageBuilder.buildToolResultMsg(
                    ToolResultBlock.error(call.getId(), CANCELLED), call, agentName);
        }

        /**
         * Hands the last message the user wrote to the agent again, under a new id because the
         * conversation keeps the original. A message the framework added is not taken for it.
         */
        private static void restoreLastUserPrompt(List<Msg> conversation, List<Msg> delta) {
            for (int i = conversation.size() - 1; i >= 0; i--) {
                Msg source = conversation.get(i);
                if (source == null || source.getRole() != MsgRole.USER || isSynthetic(source)) {
                    continue;
                }
                delta.add(
                        Msg.builderForRole(MsgRole.USER)
                                .name(source.getName())
                                .content(new ArrayList<>(source.getContent()))
                                .metadata(source.getMetadata())
                                .timestamp(source.getTimestamp())
                                .usage(source.getUsage())
                                .build());
                return;
            }
        }

        /** Tells whether the last message the framework did not add is the agent's. If it is the
         * user's, that question is still unanswered and needs no new input. */
        private static boolean agentWroteLast(List<Msg> conversation) {
            for (int i = conversation.size() - 1; i >= 0; i--) {
                Msg message = conversation.get(i);
                if (message != null && !isSynthetic(message)) {
                    return message.getRole() != MsgRole.USER;
                }
            }
            return true;
        }

        /** Tells whether every block of the content is a reasoning block. */
        private static boolean isReasoningOnly(List<ContentBlock> content) {
            return !content.isEmpty() && content.stream().allMatch(ThinkingBlock.class::isInstance);
        }

        /** Tells whether the framework added the message under the user's role, such as a
         * reminder. */
        private static boolean isSynthetic(Msg message) {
            Map<String, Object> metadata = message.getMetadata();
            return Boolean.TRUE.equals(metadata.get(Msg.METADATA_SYNTHETIC))
                    || Boolean.TRUE.equals(metadata.get(HARNESS_SYNTHETIC_KEY));
        }

        /** One fingerprint per message, or {@code null} where there is none to compare: a missing
         * message, or one the framework added. */
        private static List<MessageFingerprint> fingerprints(
                List<Msg> messages, Set<String> repeatedIds) {
            List<MessageFingerprint> fingerprints = new ArrayList<>(messages.size());
            for (Msg message : messages) {
                fingerprints.add(
                        canRepeat(message) ? MessageFingerprint.of(message, repeatedIds) : null);
            }
            return fingerprints;
        }

        /** Returns the ids that the messages hold more than once. */
        private static Set<String> repeatedIds(List<Msg> messages) {
            Map<String, Integer> counts = new HashMap<>();
            for (Msg message : messages) {
                if (message == null) {
                    continue;
                }
                String id = usableId(message);
                if (id != null) {
                    counts.merge(id, 1, Integer::sum);
                }
            }
            Set<String> repeated = new HashSet<>();
            for (Map.Entry<String, Integer> count : counts.entrySet()) {
                if (count.getValue() > 1) {
                    repeated.add(count.getKey());
                }
            }
            return repeated;
        }

        /** Tells whether the message can be compared with one of the other list. */
        private static boolean canRepeat(Msg message) {
            return message != null && !isSynthetic(message);
        }

        /** Returns the id of the message when it is not blank, or {@code null}. */
        private static String usableId(Msg message) {
            String id = message.getId();
            return id == null || id.isBlank() ? null : id;
        }

        /** Returns the text with the whitespace collapsed and trimmed. */
        private static String collapse(String text) {
            return WHITESPACE.matcher(text).replaceAll(" ").trim();
        }

        private static List<Msg> copy(List<Msg> messages) {
            return messages == null ? List.of() : new ArrayList<>(messages);
        }
    }

    /** How surely an input message repeats a conversation message. */
    private enum Match {
        /** The input message does not repeat the conversation message. */
        NONE,
        /** It has the text of a user message, and the ids do not confirm it. */
        WEAK,
        /** It is the same message. */
        SURE
    }

    /**
     * What identifies a resent message: its tool call ids and tool result ids, its text up to
     * whitespace, its attachments, the id of a user message while the client keeps its ids, and
     * the id of a message without text. A user message's attachments count by what they hold, not
     * by their kind alone. An assistant message's id does not count: the agent never sends it.
     */
    private record MessageFingerprint(
            MsgRole role,
            String id,
            String text,
            Set<String> toolCallIds,
            List<Class<? extends ContentBlock>> attachments,
            List<Source> sources,
            boolean resentReasoning,
            Set<String> toolResultIds,
            boolean delivery) {

        private static final Set<Class<? extends ContentBlock>> CARRIED_CONTENT =
                Set.of(
                        TextBlock.class,
                        ThinkingBlock.class,
                        ToolUseBlock.class,
                        ToolResultBlock.class);

        /** How surely two attachments are the same one. */
        private enum AttachmentMatch {
            SAME,
            ANOTHER,
            UNKNOWN
        }

        /** Builds the fingerprint of a message. */
        private static MessageFingerprint of(Msg message, Set<String> repeatedIds) {
            List<ContentBlock> content = message.getContent();
            String id = InputDelta.usableId(message);
            if (id != null && repeatedIds.contains(id)) {
                id = null;
            }
            Set<String> toolCallIds = new HashSet<>();
            for (ToolUseBlock call : message.getContentBlocks(ToolUseBlock.class)) {
                if (call.getId() != null) {
                    toolCallIds.add(call.getId());
                }
            }
            boolean delivery =
                    message.getRole() == MsgRole.TOOL
                            && message.hasContentBlocks(ToolResultBlock.class);
            Set<String> toolResultIds = new HashSet<>();
            if (delivery) {
                for (ToolResultBlock result : message.getContentBlocks(ToolResultBlock.class)) {
                    if (result.getId() != null) {
                        toolResultIds.add(result.getId());
                    }
                }
            }
            List<Class<? extends ContentBlock>> attachments = new ArrayList<>();
            List<Source> sources = new ArrayList<>();
            for (ContentBlock block : content) {
                if (!CARRIED_CONTENT.contains(block.getClass())) {
                    attachments.add(block.getClass());
                    sources.add(sourceOf(block));
                }
            }
            return new MessageFingerprint(
                    message.getRole(),
                    id,
                    InputDelta.collapse(message.getTextContent()),
                    toolCallIds,
                    attachments,
                    sources,
                    message.getRole() == MsgRole.ASSISTANT && InputDelta.isReasoningOnly(content),
                    toolResultIds,
                    delivery);
        }

        /** Where the content of a block of media comes from, or {@code null} for another block. */
        private static Source sourceOf(ContentBlock block) {
            if (block instanceof ImageBlock image) {
                return image.getSource();
            }
            if (block instanceof AudioBlock audio) {
                return audio.getSource();
            }
            if (block instanceof VideoBlock video) {
                return video.getSource();
            }
            if (block instanceof DocumentBlock document) {
                return document.getSource();
            }
            if (block instanceof DataBlock data) {
                return data.getSource();
            }
            return null;
        }

        /**
         * How surely the attachments are the same ones: another message when an attachment that
         * can be compared differs, and unknown where one cannot be compared.
         */
        private AttachmentMatch attachmentMatch(MessageFingerprint other) {
            AttachmentMatch match = AttachmentMatch.SAME;
            for (int i = 0; i < sources().size(); i++) {
                AttachmentMatch one = identity(sources().get(i), other.sources().get(i));
                if (one == AttachmentMatch.ANOTHER) {
                    return AttachmentMatch.ANOTHER;
                }
                if (one == AttachmentMatch.UNKNOWN) {
                    match = AttachmentMatch.UNKNOWN;
                }
            }
            return match;
        }

        /**
         * How surely two sources hold the same content. The media type is left out: the same
         * picture may come with another one or with none. Two sources of kinds the middleware
         * knows are the same only when they are of one kind and hold the same content. A source
         * of another kind is the same only while it equals the other.
         */
        private static AttachmentMatch identity(Source first, Source second) {
            if (first instanceof URLSource one && second instanceof URLSource two) {
                return one.getUrl().equals(two.getUrl())
                        ? AttachmentMatch.SAME
                        : AttachmentMatch.ANOTHER;
            }
            if (first instanceof Base64Source one && second instanceof Base64Source two) {
                return one.getData().equals(two.getData())
                        ? AttachmentMatch.SAME
                        : AttachmentMatch.ANOTHER;
            }
            if (first instanceof FileIdSource one && second instanceof FileIdSource two) {
                boolean same =
                        one.getProvider().equals(two.getProvider())
                                && one.getFileId().equals(two.getFileId());
                return same ? AttachmentMatch.SAME : AttachmentMatch.ANOTHER;
            }
            // Two attachments the middleware can look into that are not of one kind are two
            // attachments; whether one it cannot look into is the same is left to the id.
            if (known(first) && known(second)) {
                return AttachmentMatch.ANOTHER;
            }
            return first != null && first.equals(second)
                    ? AttachmentMatch.SAME
                    : AttachmentMatch.UNKNOWN;
        }

        /** Tells whether the source is of a kind the middleware can look into. */
        private static boolean known(Source source) {
            return source instanceof URLSource
                    || source instanceof Base64Source
                    || source instanceof FileIdSource;
        }

        /**
         * Tells how surely the input message repeats this conversation message: {@link Match#NONE}
         * unless the roles agree and they share a tool call id, or their text and attachments, or,
         * having no text, their id. For a user message the attachments have to be the same ones,
         * and where one cannot be compared the id has to agree.
         */
        private Match repeats(MessageFingerprint other) {
            if (delivery() || other.delivery() || role() == null || role() != other.role()) {
                return Match.NONE;
            }
            if (!Collections.disjoint(toolCallIds(), other.toolCallIds())) {
                return Match.SURE;
            }
            if (!attachments().equals(other.attachments())) {
                return Match.NONE;
            }
            boolean sameId = id() != null && id().equals(other.id());
            boolean user = role() == MsgRole.USER;
            if (text().isEmpty() || other.text().isEmpty()) {
                // A copy with text where the other has none was edited: it is another message.
                return text().isEmpty()
                                && other.text().isEmpty()
                                && sameId
                                && (!user || attachmentMatch(other) != AttachmentMatch.ANOTHER)
                        ? Match.SURE
                        : Match.NONE;
            }
            if (!text().equals(other.text())) {
                return Match.NONE;
            }
            if (user) {
                // The attachments of a user message have to be the same ones: the same words with
                // another picture are a new message. Where one cannot be compared, only the id
                // tells a resend.
                AttachmentMatch match = attachmentMatch(other);
                if (match == AttachmentMatch.ANOTHER
                        || match == AttachmentMatch.UNKNOWN && !sameId) {
                    return Match.NONE;
                }
            }
            // A client has assistant, tool and system text only by repeating the agent's. A user
            // message it may write again, so the id has to agree for the repetition to be sure.
            boolean sure = !user || sameId;
            return sure ? Match.SURE : Match.WEAK;
        }

        /** Tells whether the input message delivers the tool result this message holds. */
        private Match repeatsResult(MessageFingerprint other) {
            return delivery()
                            && other.delivery()
                            && !Collections.disjoint(toolResultIds(), other.toolResultIds())
                    ? Match.SURE
                    : Match.NONE;
        }

        /** Tells whether a client can show the message: it has text, or the user wrote it. */
        private boolean clientCanShow() {
            return !text().isEmpty() || role() == MsgRole.USER;
        }
    }
}
