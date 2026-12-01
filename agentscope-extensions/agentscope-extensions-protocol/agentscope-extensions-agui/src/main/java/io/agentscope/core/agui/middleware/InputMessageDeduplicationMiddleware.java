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

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolCallState;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.tool.ToolResultMessageBuilder;
import io.agentscope.core.util.MessageUtils;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Hands an agent only the messages of a resent conversation that it does not hold yet, for a
 * front end that resends the whole conversation on every run. Input that repeats nothing of the
 * conversation is not cut. Register it only on an agent that keeps its conversation across calls:
 * on any other agent the front end's messages are the only copy. The middleware runs in
 * {@link #onAgentStateReady} and replaces the input in place; {@link InputDelta} has the rules.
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
     * Runs before default-order business middlewares, so they observe the deduplicated input.
     * Middleware that rewrites the input should use a lower {@code order()}.
     */
    static final int ORDER = 1000;

    private static final Logger LOGGER =
            LoggerFactory.getLogger(InputMessageDeduplicationMiddleware.class);

    @Override
    public Set<ExtensionPoint> activePoints() {
        return EnumSet.of(ExtensionPoint.ON_AGENT_STATE_READY);
    }

    @Override
    public int order() {
        return ORDER;
    }

    /**
     * Replaces {@code inputMessages} in place with the messages the agent does not hold yet. Does
     * nothing when the conversation or the input is empty. The state is not modified.
     */
    @Override
    public void onAgentStateReady(
            Agent agent, RuntimeContext ctx, AgentState state, List<Msg> inputMessages) {
        List<Msg> conversation = state.getContext();
        if (conversation == null
                || conversation.isEmpty()
                || inputMessages == null
                || inputMessages.isEmpty()) {
            return;
        }
        InputDelta.Result delta =
                InputDelta.extract(
                        conversation, inputMessages, agent == null ? null : agent.getName());
        LOGGER.debug(
                "input message dedup: {} incoming messages, {} handed to the agent (session {})",
                inputMessages.size(),
                delta.messages().size(),
                ctx.getSessionId());
        inputMessages.clear();
        inputMessages.addAll(delta.messages());
    }

    /**
     * The part of a resent conversation that is new to the agent.
     *
     * <p>The newest conversation message the input repeats is the anchor: what follows its
     * counterpart is new, what lies in front of it is left out. Of the conversation, the newest 16
     * messages a client can show are examined, and up to 256 it cannot show. Messages repeat each
     * other by tool call id, by role, text and attachments, or, without text, by id; a repetition
     * is a resend when it is the first input message, when no message of the client follows the
     * anchor, or when the pairs in front of it line up. The text of a user message alone is not
     * enough: under another id it also takes a pair that repeats a reply or tool call, and no user
     * message under its own id.
     *
     * <p>Also left out: resent reasoning, copies of messages the framework added, and tool results
     * the agent is not waiting for. While the agent waits, the results it waits for and the answer
     * to a call needing approval reach it wherever the client put them. A new user message then
     * cancels every call still without a result, so that the agent goes on, unless a call needs
     * approval.
     *
     * <p>When nothing new is left and the agent waits for no result, the last user message is
     * handed over again for the agent to answer, unless the conversation ends with it unanswered.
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

        /** The messages that reach the agent, and whether the input repeated the conversation. */
        record Result(List<Msg> messages, boolean overlapFound) {}

        private InputDelta() {}

        /** Same as {@link #extract(List, List, String)} under no agent's name. */
        static Result extract(List<Msg> conversation, List<Msg> input) {
            return extract(conversation, input, null);
        }

        /** Returns what reaches the agent. Cancelled tool results carry {@code agentName}. */
        static Result extract(List<Msg> conversation, List<Msg> input, String agentName) {
            if (conversation == null
                    || conversation.isEmpty()
                    || input == null
                    || input.isEmpty()) {
                return new Result(copy(input), false);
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

            List<Msg> delta = new ArrayList<>();
            if (waiting) {
                delta.addAll(awaitedInFront(input, anchor, pending, asking));
            }
            delta.addAll(input.subList(anchor == null ? 0 : anchor[1] + 1, input.size()));
            delta = withoutResentReasoning(delta);
            delta = withoutFrameworkMessages(delta, conversation);
            if (waiting) {
                delta = withoutToolResults(delta, pending::contains);
                delta = withCancelledCalls(delta, calls, asking, agentName);
            } else {
                delta = withoutToolResults(delta, id -> false);
            }
            if (anchor != null && delta.isEmpty() && !waiting && agentWroteLast(conversation)) {
                restoreLastUserPrompt(conversation, delta);
            }
            return new Result(delta, anchor != null);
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
                if (anchor == null || anchor.isDelivery()) {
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
                if (candidate == null || candidate.isDelivery()) {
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
                if (match == Match.SURE && (i == 0 || lastOfTheClient)) {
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
                if (inFrontOf == null || (inFront == Match.NONE && inFrontOf.isDelivery())) {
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
            return inFrontOf.isDelivery()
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

        /** The nearest input index before {@code at} whose message can line up; reasoning is
         * skipped. */
        private static int precedingMessage(List<MessageFingerprint> resend, int at) {
            for (int p = at - 1; p >= 0; p--) {
                MessageFingerprint earlier = resend.get(p);
                if (earlier != null && !earlier.isResentReasoning()) {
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
         * Returns the delta without the user messages that have the text of a message the framework
         * added, which only a transcript rebuilt from the conversation can hold.
         */
        private static List<Msg> withoutFrameworkMessages(List<Msg> delta, List<Msg> conversation) {
            Set<String> texts = new HashSet<>();
            for (Msg message : conversation) {
                if (message != null && isSynthetic(message)) {
                    String text = collapse(message.getTextContent());
                    if (!text.isEmpty()) {
                        texts.add(text);
                    }
                }
            }
            if (texts.isEmpty()) {
                return delta;
            }
            List<Msg> kept = new ArrayList<>(delta.size());
            for (Msg message : delta) {
                if (message != null
                        && message.getRole() == MsgRole.USER
                        && texts.contains(collapse(message.getTextContent()))) {
                    continue;
                }
                kept.add(message);
            }
            return kept;
        }

        /** Returns the delta without the tool results {@code awaited} rejects. A message left
         * without content is dropped. */
        private static List<Msg> withoutToolResults(List<Msg> delta, Predicate<String> awaited) {
            List<Msg> kept = new ArrayList<>(delta.size());
            for (Msg message : delta) {
                if (message == null) {
                    kept.add(message);
                    continue;
                }
                List<ToolResultBlock> unawaited =
                        message.getContentBlocks(ToolResultBlock.class).stream()
                                .filter(result -> !awaited.test(result.getId()))
                                .toList();
                if (unawaited.isEmpty()) {
                    kept.add(message);
                    continue;
                }
                List<ContentBlock> remaining = new ArrayList<>(message.getContent());
                remaining.removeIf(unawaited::contains);
                if (!remaining.isEmpty()) {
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
            List<ToolUseBlock> calls = new ArrayList<>();
            for (Msg message : conversation) {
                if (message == null) {
                    continue;
                }
                for (ToolUseBlock call : message.getContentBlocks(ToolUseBlock.class)) {
                    if (pending.contains(call.getId())) {
                        calls.add(call);
                    }
                }
            }
            return calls;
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
     * whitespace, its attachments, and the id of a user message while the client keeps its ids.
     * An assistant message's id does not count: the agent generates it and never sends it.
     */
    private static final class MessageFingerprint {

        private static final Set<Class<? extends ContentBlock>> CARRIED_CONTENT =
                Set.of(
                        TextBlock.class,
                        ThinkingBlock.class,
                        ToolUseBlock.class,
                        ToolResultBlock.class);

        private final MsgRole role;
        private final String id;
        private final String text;
        private final Set<String> toolCallIds;
        private final List<Class<? extends ContentBlock>> attachments;
        private final boolean resentReasoning;
        private final Set<String> toolResultIds;
        private final boolean delivery;

        private MessageFingerprint(
                MsgRole role,
                String id,
                String text,
                Set<String> toolCallIds,
                List<Class<? extends ContentBlock>> attachments,
                boolean resentReasoning,
                Set<String> toolResultIds,
                boolean delivery) {
            this.role = role;
            this.id = id;
            this.text = text;
            this.toolCallIds = toolCallIds;
            this.attachments = attachments;
            this.resentReasoning = resentReasoning;
            this.toolResultIds = toolResultIds;
            this.delivery = delivery;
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
            return new MessageFingerprint(
                    message.getRole(),
                    id,
                    InputDelta.collapse(message.getTextContent()),
                    toolCallIds,
                    content.stream()
                            .map(ContentBlock::getClass)
                            .filter(type -> !CARRIED_CONTENT.contains(type))
                            .toList(),
                    message.getRole() == MsgRole.ASSISTANT && InputDelta.isReasoningOnly(content),
                    toolResultIds,
                    delivery);
        }

        /**
         * Tells how surely the input message repeats this conversation message: {@link Match#NONE}
         * unless the roles agree and they share a tool call id, or their text and attachments, or,
         * having no text, their id.
         */
        private Match repeats(MessageFingerprint other) {
            if (delivery || other.delivery || role == null || role != other.role) {
                return Match.NONE;
            }
            if (shares(toolCallIds, other.toolCallIds)) {
                return Match.SURE;
            }
            if (!attachments.equals(other.attachments)) {
                return Match.NONE;
            }
            if (text.isEmpty() || other.text.isEmpty()) {
                // A copy with text where the other has none was edited: it is another message.
                return text.isEmpty() && other.text.isEmpty() && id != null && id.equals(other.id)
                        ? Match.SURE
                        : Match.NONE;
            }
            if (!text.equals(other.text)) {
                return Match.NONE;
            }
            // A client has assistant, tool and system text only by repeating the agent's. A user
            // message it may write again, so the id has to agree for the repetition to be sure.
            boolean sure = role != MsgRole.USER || (id != null && id.equals(other.id));
            return sure ? Match.SURE : Match.WEAK;
        }

        /** Tells whether the input message delivers the tool result this message holds. */
        private Match repeatsResult(MessageFingerprint other) {
            return delivery && other.delivery && shares(toolResultIds, other.toolResultIds)
                    ? Match.SURE
                    : Match.NONE;
        }

        /** Tells whether the message is a tool message that delivers a result. */
        private boolean isDelivery() {
            return delivery;
        }

        /** Tells whether a client can show the message: it has text, or the user wrote it. */
        private boolean clientCanShow() {
            return !text.isEmpty() || role == MsgRole.USER;
        }

        /** Tells whether the message is nothing but reasoning that a client resent. */
        private boolean isResentReasoning() {
            return resentReasoning;
        }

        private MsgRole role() {
            return role;
        }

        private static boolean shares(Set<String> first, Set<String> second) {
            if (first.isEmpty() || second.isEmpty()) {
                return false;
            }
            Set<String> smaller = first.size() <= second.size() ? first : second;
            Set<String> larger = smaller == first ? second : first;
            for (String id : smaller) {
                if (larger.contains(id)) {
                    return true;
                }
            }
            return false;
        }
    }
}
