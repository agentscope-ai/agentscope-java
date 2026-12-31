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
package io.agentscope.extensions.model.openai.formatter;

import io.agentscope.core.internal.PromptCacheMetadata;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ModelProvenance;
import io.agentscope.extensions.model.openai.dto.OpenAIMessage;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Multi-agent formatter for OpenAI Chat Completion HTTP API.
 * Converts AgentScope Msg objects to OpenAI DTO types with multi-agent support.
 *
 * <p>This formatter extends {@link OpenAIChatFormatter} and handles conversations
 * between multiple agents by:
 * <ul>
 *   <li>Grouping multi-agent messages into conversation history</li>
 *   <li>Using special markup (e.g., history tags) to structure conversations</li>
 *   <li>Consolidating multi-agent conversations into single user messages</li>
 * </ul>
 *
 * <p>Inherits all option, tool, and tool_choice handling from {@link OpenAIChatFormatter}.
 */
public class OpenAIMultiAgentFormatter extends OpenAIChatFormatter {

    private static final String DEFAULT_CONVERSATION_HISTORY_PROMPT =
            "# Conversation History\n"
                    + "The content between <history></history> tags contains your conversation"
                    + " history\n";

    private final OpenAIConversationMerger conversationMerger;

    /**
     * Create an OpenAIMultiAgentFormatter with default conversation history prompt.
     */
    public OpenAIMultiAgentFormatter() {
        this(DEFAULT_CONVERSATION_HISTORY_PROMPT);
    }

    /**
     * Create an OpenAIMultiAgentFormatter with custom conversation history prompt.
     *
     * @param conversationHistoryPrompt The prompt to prepend before conversation history
     */
    public OpenAIMultiAgentFormatter(String conversationHistoryPrompt) {
        super();
        this.conversationMerger = new OpenAIConversationMerger(conversationHistoryPrompt);
    }

    @Override
    protected List<OpenAIMessage> doFormat(List<Msg> msgs) {
        return doFormat(msgs, null);
    }

    @Override
    protected List<OpenAIMessage> doFormat(List<Msg> msgs, GenerateOptions options) {
        validateCacheOptions(options);
        msgs = expandToolResults(msgs);
        List<OpenAIMessage> result = new ArrayList<>();
        List<Boolean> cacheDirectives = new ArrayList<>();
        boolean usePromptCacheBreakpoint = shouldUsePromptCacheBreakpoint(msgs, options);
        int resetIndex = ModelProvenance.lastReasoningReplayResetIndex(msgs);
        int cursor = 0;

        for (MessageGroup group :
                groupMessages(
                        msgs,
                        options,
                        resetIndex,
                        PromptCacheMetadata.hasConversationCacheControl(msgs, options))) {
            int groupStart = cursor;
            cursor += group.messages.size();
            switch (group.type) {
                case SYSTEM -> {
                    Msg systemMsg = group.messages.get(0);
                    result.add(convertMessage(systemMsg, false));
                    cacheDirectives.add(cacheControlDirective(systemMsg));
                }
                case TOOL_SEQUENCE -> {
                    for (int offset = 0; offset < group.messages.size(); offset++) {
                        Msg msg = group.messages.get(offset);
                        if (msg.getRole() == MsgRole.ASSISTANT || msg.getRole() == MsgRole.TOOL) {
                            OpenAIMessage openAIMsg = convertMessage(msg, hasMediaContent(msg));
                            OpenAIReasoningReplayPolicy.applyOutboundPolicy(
                                    msg, openAIMsg, options, (groupStart + offset) < resetIndex);
                            result.add(openAIMsg);
                            cacheDirectives.add(cacheControlDirective(msg));
                        }
                    }
                }
                case AGENT_CONVERSATION -> {
                    boolean preserveBoundaries =
                            usePromptCacheBreakpoint || hasAnyBlockBreakpoints(group.messages);
                    OpenAIMessage mergedMessage =
                            conversationMerger.mergeToUserMessage(
                                    group.messages,
                                    msg -> formatRoleLabel(msg.getRole()),
                                    this::convertToolResultToString,
                                    preserveBoundaries);
                    cacheDirectives.add(
                            applyMergedCacheControlMetadata(
                                    group.messages, mergedMessage, preserveBoundaries));
                    result.add(mergedMessage);
                }
                case BYPASS -> {
                    Msg bypassMsg = group.messages.get(0);
                    OpenAIMessage openAIMsg = convertMessage(bypassMsg, hasMediaContent(bypassMsg));
                    OpenAIReasoningReplayPolicy.applyOutboundPolicy(
                            bypassMsg, openAIMsg, options, groupStart < resetIndex);
                    result.add(openAIMsg);
                    cacheDirectives.add(cacheControlDirective(bypassMsg));
                }
            }
        }

        applyAutomaticCacheControl(result, cacheDirectives, options);
        normalizeCacheMarkers(result, usePromptCacheBreakpoint);
        return result;
    }

    private Boolean applyMergedCacheControlMetadata(
            List<Msg> messages, OpenAIMessage mergedMessage, boolean preserveBoundaries) {
        // A merged output has one content boundary, so the last explicit directive wins.
        boolean hasNonThinkingMessage = false;
        for (int i = messages.size() - 1; i >= 0; i--) {
            Msg message = messages.get(i);
            if (PromptCacheMetadata.isThinkingOnly(message.getContent())) {
                continue;
            }
            hasNonThinkingMessage = true;
            Boolean directive = OpenAIBaseFormatter.cacheControlDirective(message);
            if (directive != null) {
                if (!preserveBoundaries) {
                    messageConverter.applyCacheControlFromMetadata(message, mergedMessage);
                }
                return directive;
            }
        }
        return hasNonThinkingMessage ? null : Boolean.FALSE;
    }

    // ========== Private Helper Methods ==========

    /**
     * Group messages into different types (system, tool sequences, agent conversations, bypass).
     */
    private List<MessageGroup> groupMessages(
            List<Msg> msgs,
            GenerateOptions options,
            int resetIndex,
            boolean preserveCacheBoundaries) {
        List<MessageGroup> groups = new ArrayList<>();
        List<Msg> currentGroup = new ArrayList<>();
        MessageGroupType currentType = null;

        Boolean currentProjection = null;
        for (int i = 0; i < msgs.size(); i++) {
            Msg msg = msgs.get(i);
            MessageGroupType msgType = determineGroupType(msg, options, i < resetIndex);
            Boolean projection =
                    msgType == MessageGroupType.AGENT_CONVERSATION
                            ? PromptCacheMetadata.projectionDirective(msg, preserveCacheBoundaries)
                            : null;

            if (currentType == null
                    || currentType != msgType
                    || !Objects.equals(currentProjection, projection)
                    || (msgType == MessageGroupType.SYSTEM)
                    || (msgType == MessageGroupType.BYPASS)) {
                // Start new group
                if (!currentGroup.isEmpty()) {
                    groups.add(new MessageGroup(currentType, new ArrayList<>(currentGroup)));
                }
                currentGroup = new ArrayList<>();
                currentType = msgType;
            }

            currentGroup.add(msg);
            currentProjection = projection;
        }

        // Add final group
        if (!currentGroup.isEmpty()) {
            groups.add(new MessageGroup(currentType, currentGroup));
        }

        return groups;
    }

    /**
     * Determine the group type for a message.
     */
    private MessageGroupType determineGroupType(
            Msg msg, GenerateOptions options, boolean beforeResetMarker) {
        // Check for bypass flag first
        if (shouldBypassHistory(msg)) {
            return MessageGroupType.BYPASS;
        }

        return switch (msg.getRole()) {
            case SYSTEM -> MessageGroupType.SYSTEM;
            case TOOL -> MessageGroupType.TOOL_SEQUENCE;
            case USER, ASSISTANT -> {
                if (msg.hasContentBlocks(ToolUseBlock.class)) {
                    yield MessageGroupType.TOOL_SEQUENCE;
                }
                if (msg.getRole() == MsgRole.ASSISTANT
                        && hasReasoningDetails(msg)
                        && OpenAIReasoningReplayPolicy.canReplayModelBoundReasoning(
                                msg, options, beforeResetMarker)) {
                    yield MessageGroupType.TOOL_SEQUENCE;
                }
                yield MessageGroupType.AGENT_CONVERSATION;
            }
        };
    }

    /**
     * Check whether a message carries encrypted reasoning details that must be preserved
     * on an individual assistant message (cannot be merged into a user history message).
     */
    private boolean hasReasoningDetails(Msg msg) {
        ThinkingBlock tb = msg.getFirstContentBlock(ThinkingBlock.class);
        if (tb == null || tb.getMetadata() == null) {
            return false;
        }
        return tb.getMetadata().containsKey(ThinkingBlock.METADATA_REASONING_DETAILS);
    }

    /**
     * Represents a group of related messages.
     */
    private static class MessageGroup {
        private final MessageGroupType type;
        private final List<Msg> messages;

        public MessageGroup(MessageGroupType type, List<Msg> messages) {
            this.type = type;
            this.messages = messages;
        }
    }

    /**
     * Types of message groups in multi-agent conversations.
     */
    private enum MessageGroupType {
        SYSTEM, // System messages
        TOOL_SEQUENCE, // Tool use and tool result messages
        AGENT_CONVERSATION, // Regular agent conversation messages
        BYPASS // Messages that bypass history merging
    }
}
