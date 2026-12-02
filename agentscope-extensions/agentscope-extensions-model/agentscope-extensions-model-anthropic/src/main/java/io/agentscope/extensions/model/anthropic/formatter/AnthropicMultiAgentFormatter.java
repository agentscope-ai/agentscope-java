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
package io.agentscope.extensions.model.anthropic.formatter;

import com.anthropic.models.messages.CacheControlEphemeral;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.ImageBlockParam;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.TextBlockParam;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.HintBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Multi-agent formatter for Anthropic Messages API. Converts AgentScope Msg objects to Anthropic
 * SDK MessageParam objects with multi-agent support.
 *
 * <p>This formatter handles conversations between multiple agents by:
 *
 * <ul>
 *   <li>Grouping multi-agent messages into conversation history
 *   <li>Using special markup (history tags) to structure conversations
 *   <li>Consolidating multi-agent conversations into single user messages
 * </ul>
 */
public class AnthropicMultiAgentFormatter extends AnthropicBaseFormatter {

    private static final Logger log = LoggerFactory.getLogger(AnthropicMultiAgentFormatter.class);

    private static final String DEFAULT_CONVERSATION_HISTORY_PROMPT =
            "# Conversation History\n"
                    + "The content between <history></history> tags contains your conversation"
                    + " history\n";

    private final AnthropicMediaConverter mediaConverter;
    private final String conversationHistoryPrompt;

    /** Create an AnthropicMultiAgentFormatter with default conversation history prompt. */
    public AnthropicMultiAgentFormatter() {
        this(DEFAULT_CONVERSATION_HISTORY_PROMPT);
    }

    /**
     * Create an AnthropicMultiAgentFormatter with custom conversation history prompt.
     *
     * @param conversationHistoryPrompt The prompt to prepend before conversation history
     */
    public AnthropicMultiAgentFormatter(String conversationHistoryPrompt) {
        this.mediaConverter = new AnthropicMediaConverter();
        this.conversationHistoryPrompt = conversationHistoryPrompt;
    }

    @Override
    public List<MessageParam> doFormat(List<Msg> msgs) {
        CacheControlEphemeral cacheControl = buildCacheControl(formattingCacheTtl());
        List<MessageParam> result = new ArrayList<>();
        boolean firstAgentGroup = true;

        // Group messages
        List<MessageGroup> groups = groupMessages(msgs);

        for (MessageGroup group : groups) {
            switch (group.type) {
                case SYSTEM -> {
                    Msg systemMsg = group.messages.get(0);
                    result.addAll(messageConverter.convert(List.of(systemMsg), cacheControl));
                }
                case TOOL_SEQUENCE ->
                        result.addAll(formatToolSequence(group.messages, cacheControl));
                case AGENT_CONVERSATION -> {
                    result.addAll(
                            formatAgentConversation(
                                    group.messages,
                                    cacheControl,
                                    firstAgentGroup ? conversationHistoryPrompt : ""));
                    firstAgentGroup = false;
                }
            }
        }

        return result;
    }

    @Override
    public ChatResponse parseResponse(Object response, Instant startTime) {
        if (response instanceof Message message) {
            return AnthropicResponseParser.parseMessage(message, startTime);
        } else {
            throw new IllegalArgumentException("Unsupported response type: " + response.getClass());
        }
    }

    // ========== Private Helper Methods ==========

    private enum GroupType {
        SYSTEM,
        TOOL_SEQUENCE,
        AGENT_CONVERSATION
    }

    private static class MessageGroup {
        GroupType type;
        List<Msg> messages;

        MessageGroup(GroupType type, List<Msg> messages) {
            this.type = type;
            this.messages = messages;
        }
    }

    /** Group messages into system, tool sequences, and agent conversations. */
    private List<MessageGroup> groupMessages(List<Msg> msgs) {
        List<MessageGroup> groups = new ArrayList<>();
        List<Msg> currentGroup = new ArrayList<>();
        GroupType currentType = null;

        for (Msg msg : msgs) {
            GroupType msgType = determineMessageType(msg);

            if (msgType == GroupType.SYSTEM) {
                if (!currentGroup.isEmpty()) {
                    groups.add(new MessageGroup(currentType, new ArrayList<>(currentGroup)));
                    currentGroup.clear();
                }
                groups.add(new MessageGroup(GroupType.SYSTEM, List.of(msg)));
                currentType = null;
            } else if (msgType != currentType && !currentGroup.isEmpty()) {
                groups.add(new MessageGroup(currentType, new ArrayList<>(currentGroup)));
                currentGroup.clear();
                currentType = msgType;
                currentGroup.add(msg);
            } else {
                currentType = msgType;
                currentGroup.add(msg);
            }
        }

        if (!currentGroup.isEmpty()) {
            groups.add(new MessageGroup(currentType, currentGroup));
        }

        return groups;
    }

    /** Determine message type for grouping. */
    private GroupType determineMessageType(Msg msg) {
        if (msg.getRole() == MsgRole.SYSTEM
                && !msg.getContent().isEmpty()
                && !(msg.getContent().get(0) instanceof ToolResultBlock)) {
            return GroupType.SYSTEM;
        }

        boolean hasToolUse = msg.hasContentBlocks(ToolUseBlock.class);
        boolean hasToolResult = msg.hasContentBlocks(ToolResultBlock.class);

        if (hasToolUse || hasToolResult) {
            return GroupType.TOOL_SEQUENCE;
        }

        return GroupType.AGENT_CONVERSATION;
    }

    /** Format tool sequence (tool calls and results). */
    private List<MessageParam> formatToolSequence(
            List<Msg> messages, CacheControlEphemeral cacheControl) {
        return messageConverter.convert(messages, cacheControl);
    }

    /** Format agent conversation messages with history tags and manual cache breakpoints. */
    private List<MessageParam> formatAgentConversation(
            List<Msg> messages, CacheControlEphemeral cacheControl, String prompt) {
        if (!hasManualBreakpoints(messages)) {
            // Merge conversation with history tags (legacy unmodified path)
            List<Object> conversationBlocks =
                    AnthropicConversationMerger.mergeConversation(messages, prompt);

            List<ContentBlockParam> contentBlocks = new ArrayList<>();
            for (Object block : conversationBlocks) {
                if (block instanceof String text) {
                    contentBlocks.add(
                            ContentBlockParam.ofText(TextBlockParam.builder().text(text).build()));
                } else if (block instanceof ImageBlock ib) {
                    try {
                        ImageBlockParam imageParam = mediaConverter.convertImageBlock(ib);
                        contentBlocks.add(ContentBlockParam.ofImage(imageParam));
                    } catch (Exception e) {
                        log.warn("Failed to process ImageBlock in multi-agent conversation: {}", e);
                    }
                } else if (block instanceof DataBlock db) {
                    try {
                        contentBlocks.add(
                                ContentBlockParam.ofImage(mediaConverter.convertDataBlock(db)));
                    } catch (Exception e) {
                        log.warn("Failed to process DataBlock in multi-agent conversation: {}", e);
                    }
                } else if (block instanceof DocumentBlock db) {
                    try {
                        contentBlocks.add(
                                ContentBlockParam.ofDocument(
                                        mediaConverter.convertDocumentBlock(db)));
                    } catch (Exception e) {
                        throw new IllegalArgumentException(
                                "Failed to process DocumentBlock in multi-agent conversation: "
                                        + db.getId(),
                                e);
                    }
                }
            }

            if (contentBlocks.isEmpty()) {
                return List.of();
            }
            return List.of(MessageParam.ofUserOfContentBlockParams(contentBlocks));
        }

        List<ContentBlockParam> contentBlocks = new ArrayList<>();
        List<String> accumulatedText = new ArrayList<>();
        for (Msg msg : messages) {
            int partsBefore = contentBlocks.size();
            int textBefore = accumulatedText.size();
            Set<Integer> breakpointBlocks = resolveBreakpointBlocks(msg);
            List<ContentBlock> blocks = msg.getContent();
            if (blocks != null) {
                for (int blockIndex = 0; blockIndex < blocks.size(); blockIndex++) {
                    ContentBlock block = blocks.get(blockIndex);
                    boolean markBreakpoint = breakpointBlocks.contains(blockIndex);
                    boolean bufferedText = false;
                    ContentBlockParam mediaParam = null;
                    if (block instanceof TextBlock tb) {
                        String msgName =
                                msg.getName() != null ? msg.getName() : msg.getRole().name();
                        accumulatedText.add(msgName + ": " + tb.getText());
                        bufferedText = true;
                    } else if (block instanceof HintBlock hb) {
                        String msgName =
                                msg.getName() != null ? msg.getName() : msg.getRole().name();
                        accumulatedText.add(msgName + ": " + hb.getHint());
                        bufferedText = true;
                    } else if (block instanceof ImageBlock ib) {
                        flushTextSegment(accumulatedText, contentBlocks, false, cacheControl);
                        try {
                            mediaParam =
                                    ContentBlockParam.ofImage(mediaConverter.convertImageBlock(ib));
                        } catch (Exception e) {
                            log.warn(
                                    "Failed to process ImageBlock in multi-agent conversation: {}",
                                    e);
                        }
                    } else if (block instanceof DataBlock db) {
                        flushTextSegment(accumulatedText, contentBlocks, false, cacheControl);
                        try {
                            mediaParam =
                                    ContentBlockParam.ofImage(mediaConverter.convertDataBlock(db));
                        } catch (Exception e) {
                            log.warn(
                                    "Failed to process DataBlock in multi-agent conversation: {}",
                                    e);
                        }
                    } else if (block instanceof DocumentBlock db) {
                        flushTextSegment(accumulatedText, contentBlocks, false, cacheControl);
                        try {
                            mediaParam =
                                    ContentBlockParam.ofDocument(
                                            mediaConverter.convertDocumentBlock(db));
                        } catch (Exception e) {
                            throw new IllegalArgumentException(
                                    "Failed to process DocumentBlock in multi-agent conversation: "
                                            + db.getId(),
                                    e);
                        }
                    }
                    if (mediaParam != null) {
                        if (markBreakpoint) {
                            ContentBlockParam marked =
                                    AnthropicBaseFormatter.withCacheControl(
                                            mediaParam, cacheControl);
                            mediaParam = marked != null ? marked : mediaParam;
                        }
                        contentBlocks.add(mediaParam);
                    } else if (markBreakpoint && bufferedText) {
                        flushTextSegment(accumulatedText, contentBlocks, true, cacheControl);
                    }
                }
            }
            if (Boolean.TRUE.equals(cacheControlDirective(msg))
                    && (contentBlocks.size() > partsBefore
                            || accumulatedText.size() > textBefore)) {
                flushTextSegment(accumulatedText, contentBlocks, false, cacheControl);
                markLastCacheableContentBlock(contentBlocks, cacheControl);
            }
        }
        flushTextSegment(accumulatedText, contentBlocks, false, cacheControl);

        if (contentBlocks.isEmpty()) {
            return List.of();
        }

        return List.of(
                MessageParam.ofUserOfContentBlockParams(
                        wrapWithHistoryTags(contentBlocks, prompt)));
    }

    private static boolean hasManualBreakpoints(List<Msg> messages) {
        for (Msg msg : messages) {
            if (!resolveBreakpointBlocks(msg).isEmpty()
                    || Boolean.TRUE.equals(cacheControlDirective(msg))) {
                return true;
            }
        }
        return false;
    }

    private static void flushTextSegment(
            List<String> accumulatedText,
            List<ContentBlockParam> contentBlocks,
            boolean breakpoint,
            CacheControlEphemeral cacheControl) {
        if (!accumulatedText.isEmpty()) {
            TextBlockParam.Builder tb =
                    TextBlockParam.builder().text(String.join("\n", accumulatedText));
            if (breakpoint) {
                tb.cacheControl(cacheControl);
            }
            contentBlocks.add(ContentBlockParam.ofText(tb.build()));
            accumulatedText.clear();
        }
    }

    private static List<ContentBlockParam> wrapWithHistoryTags(
            List<ContentBlockParam> blocks, String prompt) {
        List<ContentBlockParam> result = new ArrayList<>();
        ContentBlockParam first = blocks.get(0);
        if (first.isText()) {
            TextBlockParam firstText = first.asText();
            result.add(
                    ContentBlockParam.ofText(
                            firstText.toBuilder()
                                    .text(prompt + "<history>\n" + firstText.text())
                                    .build()));
            for (int i = 1; i < blocks.size(); i++) {
                result.add(blocks.get(i));
            }
        } else {
            result.add(
                    ContentBlockParam.ofText(
                            TextBlockParam.builder().text(prompt + "<history>\n").build()));
            result.addAll(blocks);
        }

        int lastIdx = result.size() - 1;
        ContentBlockParam last = result.get(lastIdx);
        // 结束标签不能进入已标记的内容块，否则追加历史会改变缓存前缀。
        if (last.isText() && last.asText().cacheControl().isEmpty()) {
            TextBlockParam lastText = last.asText();
            result.set(
                    lastIdx,
                    ContentBlockParam.ofText(
                            lastText.toBuilder().text(lastText.text() + "\n</history>").build()));
        } else {
            result.add(
                    ContentBlockParam.ofText(TextBlockParam.builder().text("</history>").build()));
        }
        return result;
    }

    private static void markLastCacheableContentBlock(
            List<ContentBlockParam> blocks, CacheControlEphemeral cacheControl) {
        for (int i = blocks.size() - 1; i >= 0; i--) {
            ContentBlockParam marked =
                    AnthropicBaseFormatter.withCacheControl(blocks.get(i), cacheControl);
            if (marked != null) {
                blocks.set(i, marked);
                return;
            }
        }
    }
}
