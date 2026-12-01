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
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.util.MessageUtils;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Hands an agent only the messages of a resent conversation that it does not hold yet.
 *
 * <p>The middleware runs when the call's {@link AgentState} is ready, before the input reaches
 * the agent, and replaces the input in place. It is for a front end that resends the whole
 * conversation on every run while the agent keeps its conversation across calls. An incremental
 * input is left unchanged.
 *
 * <p>A message of the conversation is recognized in the input by the tool call or tool result ids
 * it carries, by its text, or by its id when it has no text. {@link InputDelta} describes how the
 * overlap is located and what happens to tool results the agent is not waiting for.
 *
 * <p>Do not register it on an agent that keeps no conversation: the front end's messages are then
 * the only copy, and nothing overlaps.
 *
 * <pre>{@code
 * ReActAgent agent = ReActAgent.builder()
 *         // ...
 *         .middleware(new InputMessageDeduplicationMiddleware())
 *         .build();
 * }</pre>
 */
public class InputMessageDeduplicationMiddleware implements MiddlewareBase {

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
     *
     * @param agent the agent instance
     * @param ctx per-call runtime context
     * @param state this call's just-ready persisted state
     * @param inputMessages this call's private mutable input copy
     */
    @Override
    public void onAgentStateReady(
            Agent agent, RuntimeContext ctx, AgentState state, List<Msg> inputMessages) {
        List<Msg> conversation = state.getContext();
        if (conversation.isEmpty() || inputMessages == null || inputMessages.isEmpty()) {
            return;
        }
        InputDelta.Result delta = InputDelta.extract(conversation, inputMessages);
        LOGGER.debug(
                "input message dedup: {} of {} incoming messages reach the agent (session {})",
                delta.messages().size(),
                inputMessages.size(),
                ctx.getSessionId());
        inputMessages.clear();
        inputMessages.addAll(delta.messages());
    }

    /**
     * The part of a resent conversation that is new to the agent.
     *
     * <p>The agent's conversation and the input are compared from their ends. The newest
     * conversation message that the input repeats is the anchor, and the input after its
     * counterpart is what is new. When several input messages repeat the anchor, the one whose
     * earlier messages also repeat the conversation before the anchor is taken.
     *
     * <p>A conversation message the client never shows, such as a server-side tool call, is stepped
     * over while looking for the anchor. A candidate found that way is trusted only when a tool id
     * identifies it, or when earlier messages line up as well, so that one repeated message in an
     * otherwise new input is not mistaken for a resend. While the agent waits for tool results, the
     * anchor may instead be followed by new input.
     *
     * <p>While the agent waits for tool results, tool results it is not waiting for are dropped, so
     * the agent only sees the results it asked for.
     *
     * <p>When nothing new follows the anchor and the agent is not waiting for tool results, the
     * last message the user wrote is handed over again under a new id for the agent to answer.
     * Input that repeats nothing from the conversation is returned unchanged.
     */
    static final class InputDelta {

        /** How far back from the end of the conversation an anchor is looked for. */
        private static final int ANCHOR_WINDOW = 16;

        /** How many pairs of earlier messages are compared to tell identical candidates apart. */
        private static final int CONTEXT_LIMIT = 8;

        /** How many candidates for one anchor are compared at most. */
        private static final int CANDIDATE_LIMIT = 32;

        /** The messages that are new, and whether the input continued the conversation. */
        record Result(List<Msg> messages, boolean overlapFound) {}

        private InputDelta() {}

        /**
         * Returns the messages of the input that the agent does not hold yet.
         *
         * @param conversation the agent's conversation, read-only
         * @param input this call's input, read-only
         * @return the new messages, and whether the input continued the conversation
         */
        static Result extract(List<Msg> conversation, List<Msg> input) {
            if (conversation == null
                    || conversation.isEmpty()
                    || input == null
                    || input.isEmpty()) {
                return new Result(copy(input), false);
            }
            List<MessageFingerprint> context = fingerprints(conversation);
            List<MessageFingerprint> resend = fingerprints(input);
            Set<String> pending = MessageUtils.pendingToolUseIds(conversation);
            int[] anchor = locateAnchor(context, resend, !pending.isEmpty());

            List<Msg> delta =
                    new ArrayList<>(
                            input.subList(anchor == null ? 0 : anchor[1] + 1, input.size()));
            if (anchor != null) {
                delta = withoutResentReasoning(delta);
            }
            if (!pending.isEmpty()) {
                return new Result(withoutStaleToolResults(delta, pending), anchor != null);
            }
            if (anchor != null && delta.isEmpty()) {
                restoreLastUserPrompt(conversation, delta);
            }
            return new Result(delta, anchor != null);
        }

        /**
         * Finds the newest conversation message that the input repeats.
         *
         * @param context the conversation fingerprints
         * @param resend the input fingerprints
         * @param waiting whether the agent waits for tool results
         * @return the conversation index and the input index of the counterpart, or {@code null}
         *     when the input repeats nothing
         */
        private static int[] locateAnchor(
                List<MessageFingerprint> context,
                List<MessageFingerprint> resend,
                boolean waiting) {
            int newest = context.size() - 1;
            for (int k = newest; k >= 0 && k > newest - ANCHOR_WINDOW; k--) {
                MessageFingerprint anchor = context.get(k);
                if (anchor == null) {
                    continue;
                }
                int candidate = bestCounterpart(anchor, k, context, resend);
                if (candidate < 0) {
                    continue;
                }
                if (k == newest
                        || continuesConversation(anchor, k, candidate, context, resend, waiting)) {
                    return new int[] {k, candidate};
                }
            }
            return null;
        }

        /**
         * Tells whether a candidate found behind the newest conversation message is a resend and
         * not an unrelated repeat: earlier messages line up, a tool id identifies it, or, while
         * the agent waits for tool results, the candidate is followed by more input.
         */
        private static boolean continuesConversation(
                MessageFingerprint anchor,
                int k,
                int candidate,
                List<MessageFingerprint> context,
                List<MessageFingerprint> resend,
                boolean waiting) {
            if (contextDepth(k, candidate, context, resend) > 0) {
                return true;
            }
            if (waiting) {
                return candidate < resend.size() - 1;
            }
            return anchor.matchesByToolIds(resend.get(candidate));
        }

        /**
         * Returns the input index of the counterpart that repeats the anchor best, or {@code -1}.
         * Among counterparts with the same context the latest one wins.
         */
        private static int bestCounterpart(
                MessageFingerprint anchor,
                int k,
                List<MessageFingerprint> context,
                List<MessageFingerprint> resend) {
            int best = -1;
            int bestDepth = -1;
            for (int i = resend.size() - 1, seen = 0; i >= 0 && seen < CANDIDATE_LIMIT; i--) {
                MessageFingerprint candidate = resend.get(i);
                if (candidate == null || !anchor.matches(candidate)) {
                    continue;
                }
                seen++;
                int depth = contextDepth(k, i, context, resend);
                if (depth > bestDepth) {
                    best = i;
                    bestDepth = depth;
                }
            }
            return best;
        }

        /**
         * Counts, backwards from the conversation message at {@code k}, how many messages in a row
         * the input repeats with messages before {@code candidate}, in order. Conversation
         * messages the input does not contain at all are skipped.
         */
        private static int contextDepth(
                int k,
                int candidate,
                List<MessageFingerprint> context,
                List<MessageFingerprint> resend) {
            int depth = 0;
            int before = candidate - 1;
            for (int p = k - 1; p >= 0 && depth < CONTEXT_LIMIT; p--) {
                MessageFingerprint earlier = context.get(p);
                if (earlier == null) {
                    continue;
                }
                int hit = lastMatch(earlier, resend, before);
                if (hit >= 0) {
                    depth++;
                    before = hit - 1;
                } else if (lastMatch(earlier, resend, resend.size() - 1) >= 0) {
                    break;
                }
            }
            return depth;
        }

        /**
         * Returns the greatest input index up to {@code upTo} whose message repeats {@code target},
         * or {@code -1} when there is none.
         */
        private static int lastMatch(
                MessageFingerprint target, List<MessageFingerprint> resend, int upTo) {
            for (int i = Math.min(upTo, resend.size() - 1); i >= 0; i--) {
                MessageFingerprint candidate = resend.get(i);
                if (candidate != null && target.matches(candidate)) {
                    return i;
                }
            }
            return -1;
        }

        /**
         * Returns the delta without assistant messages that carry nothing but reasoning. A client
         * does not author those; it can only have resent them.
         */
        private static List<Msg> withoutResentReasoning(List<Msg> delta) {
            List<Msg> kept = new ArrayList<>(delta.size());
            for (Msg message : delta) {
                if (message == null
                        || message.getRole() != MsgRole.ASSISTANT
                        || !MessageFingerprint.of(message).isReasoningOnly()) {
                    kept.add(message);
                }
            }
            return kept;
        }

        /**
         * Returns the delta without the tool results whose id is not in {@code pending}. A message
         * left without content is dropped.
         */
        private static List<Msg> withoutStaleToolResults(List<Msg> delta, Set<String> pending) {
            List<Msg> kept = new ArrayList<>(delta.size());
            for (Msg message : delta) {
                if (message == null) {
                    kept.add(message);
                    continue;
                }
                List<ToolResultBlock> stale =
                        message.getContentBlocks(ToolResultBlock.class).stream()
                                .filter(result -> !pending.contains(result.getId()))
                                .toList();
                if (stale.isEmpty()) {
                    kept.add(message);
                    continue;
                }
                List<ContentBlock> remaining = new ArrayList<>(message.getContent());
                remaining.removeIf(stale::contains);
                if (!remaining.isEmpty()) {
                    kept.add(message.withContent(List.copyOf(remaining)));
                }
            }
            return kept;
        }

        /**
         * Hands the last message the user wrote to the agent again, with a new id so it does not
         * duplicate the message the conversation already holds. A message the framework added
         * under the user's role, such as a reminder, is not taken for it.
         */
        private static void restoreLastUserPrompt(List<Msg> conversation, List<Msg> delta) {
            for (int i = conversation.size() - 1; i >= 0; i--) {
                Msg source = conversation.get(i);
                if (source == null
                        || source.getRole() != MsgRole.USER
                        || Boolean.TRUE.equals(source.getMetadata().get(Msg.METADATA_SYNTHETIC))) {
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

        /**
         * Returns one fingerprint per message, in order, with {@code null} for a missing message.
         */
        private static List<MessageFingerprint> fingerprints(List<Msg> messages) {
            List<MessageFingerprint> fingerprints = new ArrayList<>(messages.size());
            for (Msg message : messages) {
                fingerprints.add(message == null ? null : MessageFingerprint.of(message));
            }
            return fingerprints;
        }

        private static List<Msg> copy(List<Msg> messages) {
            return messages == null ? List.of() : new ArrayList<>(messages);
        }
    }

    /**
     * The properties of a message that survive a round trip through a client and identify the
     * message when the client resends the conversation.
     *
     * <p>Tool call ids and tool result ids are stable: a client echoes them in the tool calls of
     * its assistant messages and in its tool messages. The text is stable up to whitespace and to
     * how it is split into blocks. A message id is not stable for assistant messages: the agent
     * generates it, and the id the client receives for one is derived from it, so an id identifies
     * a message only when the message has no text.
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
        private final Set<String> toolUseIds;
        private final Set<String> toolResultIds;
        private final List<Class<? extends ContentBlock>> attachments;
        private final boolean reasoningOnly;

        private MessageFingerprint(
                MsgRole role,
                String id,
                String text,
                Set<String> toolUseIds,
                Set<String> toolResultIds,
                List<Class<? extends ContentBlock>> attachments,
                boolean reasoningOnly) {
            this.role = role;
            this.id = id;
            this.text = text;
            this.toolUseIds = toolUseIds;
            this.toolResultIds = toolResultIds;
            this.attachments = attachments;
            this.reasoningOnly = reasoningOnly;
        }

        /**
         * Builds the fingerprint of a message.
         *
         * @param message the message
         * @return the fingerprint
         */
        private static MessageFingerprint of(Msg message) {
            List<ContentBlock> content = message.getContent();
            Set<String> toolUseIds = new HashSet<>();
            for (ToolUseBlock use : message.getContentBlocks(ToolUseBlock.class)) {
                if (use.getId() != null) {
                    toolUseIds.add(use.getId());
                }
            }
            Set<String> toolResultIds = new HashSet<>();
            for (ToolResultBlock result : message.getContentBlocks(ToolResultBlock.class)) {
                if (result.getId() != null) {
                    toolResultIds.add(result.getId());
                }
            }
            return new MessageFingerprint(
                    message.getRole(),
                    message.getId(),
                    message.getTextContent().replaceAll("\\s+", " ").trim(),
                    toolUseIds,
                    toolResultIds,
                    content.stream()
                            .map(ContentBlock::getClass)
                            .filter(type -> !CARRIED_CONTENT.contains(type))
                            .toList(),
                    !content.isEmpty()
                            && content.stream().allMatch(ThinkingBlock.class::isInstance));
        }

        /**
         * Tells whether both fingerprints describe the same message.
         *
         * @param other the fingerprint of another message
         * @return {@code true} when they share a tool id, or when they have the same role, text and
         *     attachments, or when they have the same id and no text
         */
        private boolean matches(MessageFingerprint other) {
            return matchesByToolIds(other) || matchesByText(other);
        }

        /**
         * Tells whether both fingerprints carry the same tool call id or the same tool result id.
         *
         * @param other the fingerprint of another message
         * @return {@code true} when a tool id is shared and the roles agree
         */
        private boolean matchesByToolIds(MessageFingerprint other) {
            return sameRole(other)
                    && (shares(toolUseIds, other.toolUseIds)
                            || shares(toolResultIds, other.toolResultIds));
        }

        /**
         * Tells whether both fingerprints have the same role, the same non-empty text and the same
         * attachments, or the same id when the message has no text.
         *
         * @param other the fingerprint of another message
         * @return {@code true} when the content identifies them as the same message
         */
        private boolean matchesByText(MessageFingerprint other) {
            if (!sameRole(other) || !attachments.equals(other.attachments)) {
                return false;
            }
            return text.isEmpty() ? id != null && id.equals(other.id) : text.equals(other.text);
        }

        /**
         * Tells whether the message is an assistant message that consists of nothing but reasoning.
         *
         * @return {@code true} when every block of the message is a reasoning block
         */
        private boolean isReasoningOnly() {
            return reasoningOnly;
        }

        private boolean sameRole(MessageFingerprint other) {
            return role != null && role == other.role;
        }

        private static boolean shares(Set<String> first, Set<String> second) {
            return !first.isEmpty() && !second.isEmpty() && intersects(first, second);
        }

        private static boolean intersects(Set<String> first, Set<String> second) {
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
