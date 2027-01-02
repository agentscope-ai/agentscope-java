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
package io.agentscope.extensions.model.dashscope.formatter;

import io.agentscope.core.formatter.AbstractBaseFormatter;
import io.agentscope.core.internal.PromptCacheMetadata;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.extensions.model.dashscope.dto.DashScopeContentPart;
import io.agentscope.extensions.model.dashscope.dto.DashScopeInput;
import io.agentscope.extensions.model.dashscope.dto.DashScopeMessage;
import io.agentscope.extensions.model.dashscope.dto.DashScopeParameters;
import io.agentscope.extensions.model.dashscope.dto.DashScopeRequest;
import io.agentscope.extensions.model.dashscope.dto.DashScopeResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * DashScope formatter for multi-agent conversations.
 * Converts AgentScope Msg objects to DashScope DTO Message objects with multi-agent support.
 * Collapses multi-agent conversation into a single user message with history tags.
 *
 * <p><b>ThinkingBlock Handling:</b> ThinkingBlock content is filtered out and NOT sent to
 * DashScope API. It is stored in memory but excluded from all formatted messages.
 */
public class DashScopeMultiAgentFormatter
        extends AbstractBaseFormatter<DashScopeMessage, DashScopeResponse, DashScopeRequest> {

    private static final Logger log = LoggerFactory.getLogger(DashScopeMultiAgentFormatter.class);

    private static final String DEFAULT_CONVERSATION_HISTORY_PROMPT =
            "# Conversation History\n"
                    + "The content between <history></history> tags contains your conversation"
                    + " history\n";

    private final DashScopeMessageConverter messageConverter;
    private final DashScopeResponseParser responseParser;
    private final DashScopeToolsHelper toolsHelper;
    private final DashScopeConversationMerger conversationMerger;
    private final String conversationHistoryPrompt;

    /**
     * Create a DashScopeMultiAgentFormatter with default conversation history prompt.
     */
    public DashScopeMultiAgentFormatter() {
        this(DEFAULT_CONVERSATION_HISTORY_PROMPT);
    }

    /**
     * Create a DashScopeMultiAgentFormatter with custom conversation history prompt.
     *
     * @param conversationHistoryPrompt The prompt to prepend before conversation history
     */
    public DashScopeMultiAgentFormatter(String conversationHistoryPrompt) {
        this.messageConverter = new DashScopeMessageConverter(this::convertToolResultToString);
        this.responseParser = new DashScopeResponseParser();
        this.toolsHelper = new DashScopeToolsHelper();
        this.conversationMerger = new DashScopeConversationMerger(conversationHistoryPrompt);
        this.conversationHistoryPrompt = conversationHistoryPrompt;
    }

    @Override
    protected List<DashScopeMessage> doFormat(List<Msg> msgs) {
        return doFormat(msgs, null);
    }

    @Override
    protected List<DashScopeMessage> doFormat(List<Msg> msgs, GenerateOptions options) {
        List<DashScopeMessage> result = new ArrayList<>();
        List<Boolean> cacheDirectives = new ArrayList<>();
        int startIndex = 0;

        // Process system message first (if any) - output separately
        if (!msgs.isEmpty() && msgs.get(0).getRole() == MsgRole.SYSTEM) {
            Msg systemMsg = msgs.get(0);
            DashScopeMessage formattedSystemMessage =
                    DashScopeMessage.builder()
                            .role("system")
                            .content(extractTextContent(systemMsg))
                            .build();
            messageConverter.applyCacheControlFromMetadata(systemMsg, formattedSystemMessage);
            result.add(formattedSystemMessage);
            cacheDirectives.add(DashScopeChatFormatter.cacheControlDirective(systemMsg));
            startIndex = 1;
        }

        // Group remaining messages and process each group
        List<MessageGroup> groups =
                groupMessagesSequentially(
                        msgs.subList(startIndex, msgs.size()),
                        PromptCacheMetadata.hasConversationCacheControl(msgs, options));
        boolean isFirstAgentMessage = true;

        for (MessageGroup group : groups) {
            if (group.type == GroupType.AGENT_MESSAGE) {
                for (Msg msg : group.messages) {
                    DashScopeChatFormatter.appendDocumentMessages(msg, result, cacheDirectives);
                }
                // Format agent messages with conversation history
                String historyPrompt = isFirstAgentMessage ? conversationHistoryPrompt : "";
                DashScopeMessage mergedMessage =
                        conversationMerger.mergeToMessage(
                                group.messages,
                                msg -> msg.getName() != null ? msg.getName() : "Unknown",
                                this::convertToolResultToString,
                                historyPrompt);
                cacheDirectives.add(applyMergedCacheControlMetadata(group.messages, mergedMessage));
                result.add(mergedMessage);
                isFirstAgentMessage = false;
            } else if (group.type == GroupType.TOOL_SEQUENCE) {
                // Format tool sequence directly
                for (Msg msg : group.messages) {
                    if (msg.getRole() == MsgRole.ASSISTANT) {
                        result.add(formatAssistantToolCall(msg));
                        cacheDirectives.add(DashScopeChatFormatter.cacheControlDirective(msg));
                    } else if (msg.getRole() == MsgRole.TOOL
                            || (msg.getRole() == MsgRole.SYSTEM
                                    && msg.hasContentBlocks(ToolResultBlock.class))) {
                        result.add(formatToolResult(msg));
                        cacheDirectives.add(DashScopeChatFormatter.cacheControlDirective(msg));
                    }
                }
            }
        }

        DashScopeChatFormatter.applyAutomaticCacheControl(result, cacheDirectives, options);
        DashScopeChatFormatter.validateDocumentUrlLimit(result);
        return result;
    }

    @Override
    public ChatResponse parseResponse(DashScopeResponse result, Instant startTime) {
        return responseParser.parseResponse(result, startTime);
    }

    @Override
    public void applyOptions(
            DashScopeRequest request, GenerateOptions options, GenerateOptions defaultOptions) {
        DashScopeParameters params = request.getParameters();
        if (params == null) {
            params = DashScopeParameters.builder().build();
            request.setParameters(params);
        }
        toolsHelper.applyOptions(params, options, defaultOptions);
    }

    @Override
    public void applyTools(DashScopeRequest request, List<ToolSchema> tools) {
        DashScopeParameters params = request.getParameters();
        if (params == null) {
            params = DashScopeParameters.builder().build();
            request.setParameters(params);
        }
        params.setTools(toolsHelper.convertTools(tools));
    }

    @Override
    public void applyToolChoice(DashScopeRequest request, ToolChoice toolChoice) {
        DashScopeParameters params = request.getParameters();
        if (params == null) {
            params = DashScopeParameters.builder().build();
            request.setParameters(params);
        }
        toolsHelper.applyToolChoice(params, toolChoice);
    }

    /** Format multimodal messages with the model card's input MIME types, if known. */
    public List<DashScopeMessage> formatMultiModal(
            List<Msg> messages, GenerateOptions options, List<String> inputTypes) {
        return formatMultiModal(messages, options);
    }

    /**
     * Format AgentScope Msg objects to DashScope MultiModal message format.
     * This method is used for vision models that require the MultiModalConversation API.
     *
     * <p>Processing steps:
     * 1. Process system message (if any)
     * 2. Group remaining messages into "agent_message" and "tool_sequence"
     * 3. Process each group in order, with first agent_message having history prompt
     *
     * @param msgs The AgentScope messages to convert
     * @return List of DashScopeMessage objects with multimodal content
     */
    public List<DashScopeMessage> formatMultiModal(List<Msg> msgs) {
        return formatMultiModal(msgs, null);
    }

    /**
     * Format AgentScope Msg objects to DashScope MultiModal message format using request-scoped
     * generation options.
     *
     * @param msgs The AgentScope messages to convert
     * @param options request-scoped generation options; may be {@code null}
     * @return List of DashScopeMessage objects with multimodal content
     */
    public List<DashScopeMessage> formatMultiModal(List<Msg> msgs, GenerateOptions options) {
        DashScopeChatFormatter.checkDocumentUrlsForMultimodalEndpoint(msgs);
        List<DashScopeMessage> result = new ArrayList<>();
        List<Boolean> cacheDirectives = new ArrayList<>();
        int startIndex = 0;

        // Process system message first (if any)
        if (!msgs.isEmpty() && msgs.get(0).getRole() == MsgRole.SYSTEM) {
            Msg systemMsg = msgs.get(0);
            DashScopeMessage formattedSystemMessage =
                    DashScopeMessage.builder()
                            .role("system")
                            .content(
                                    List.of(
                                            DashScopeContentPart.text(
                                                    extractTextContent(systemMsg))))
                            .build();
            messageConverter.applyCacheControlFromMetadata(systemMsg, formattedSystemMessage);
            result.add(formattedSystemMessage);
            cacheDirectives.add(DashScopeChatFormatter.cacheControlDirective(systemMsg));
            startIndex = 1;
        }

        // Group remaining messages and process each group
        List<MessageGroup> groups =
                groupMessagesSequentially(
                        msgs.subList(startIndex, msgs.size()),
                        PromptCacheMetadata.hasConversationCacheControl(msgs, options));
        boolean isFirstAgentMessage = true;

        for (MessageGroup group : groups) {
            if (group.type == GroupType.AGENT_MESSAGE) {
                for (Msg msg : group.messages) {
                    DashScopeChatFormatter.appendDocumentMessages(msg, result, cacheDirectives);
                }
                // Format agent messages with conversation history
                DashScopeMessage mergedMessage =
                        conversationMerger.mergeToMultiModalMessage(
                                group.messages,
                                msg -> msg.getName() != null ? msg.getName() : "Unknown",
                                this::convertToolResultToString,
                                isFirstAgentMessage);
                cacheDirectives.add(applyMergedCacheControlMetadata(group.messages, mergedMessage));
                result.add(mergedMessage);
                isFirstAgentMessage = false;
            } else if (group.type == GroupType.TOOL_SEQUENCE) {
                // Format tool sequence directly
                for (Msg msg : group.messages) {
                    DashScopeMessage message = messageConverter.convertToMessage(msg, true);
                    result.add(message);
                    cacheDirectives.add(DashScopeChatFormatter.cacheControlDirective(msg));
                }
            }
        }

        DashScopeChatFormatter.applyAutomaticCacheControl(result, cacheDirectives, options);
        DashScopeChatFormatter.validateDocumentUrlLimit(result);
        return result;
    }

    /**
     * Build a complete DashScopeRequest for the API call.
     *
     * @param model Model name
     * @param messages Formatted DashScope messages
     * @param stream Whether to enable streaming
     * @return Complete DashScopeRequest ready for API call
     */
    public DashScopeRequest buildRequest(
            String model, List<DashScopeMessage> messages, boolean stream) {
        DashScopeParameters params =
                DashScopeParameters.builder().incrementalOutput(stream).build();

        return DashScopeRequest.builder()
                .model(model)
                .input(DashScopeInput.builder().messages(messages).build())
                .parameters(params)
                .build();
    }

    // ========== Private Helper Methods ==========

    /**
     * Group messages sequentially into agent_message and tool_sequence groups.
     *
     * @param msgs Messages to group (excluding system message)
     * @return List of MessageGroup objects in order
     */
    private List<MessageGroup> groupMessagesSequentially(
            List<Msg> msgs, boolean preserveCacheBoundaries) {
        List<MessageGroup> result = new ArrayList<>();
        if (msgs.isEmpty()) {
            return result;
        }

        GroupType currentType = null;
        List<Msg> currentGroup = new ArrayList<>();

        Boolean currentProjection = null;
        for (Msg msg : expandToolResults(msgs)) {
            boolean isToolRelated =
                    msg.getRole() == MsgRole.TOOL
                            || msg.hasContentBlocks(ToolUseBlock.class)
                            || msg.hasContentBlocks(ToolResultBlock.class);

            GroupType msgType = isToolRelated ? GroupType.TOOL_SEQUENCE : GroupType.AGENT_MESSAGE;

            Boolean projection =
                    isToolRelated
                            ? null
                            : PromptCacheMetadata.projectionDirective(msg, preserveCacheBoundaries);
            if (currentType == null) {
                // First message
                currentType = msgType;
                currentGroup.add(msg);
            } else if (currentType == msgType && Objects.equals(currentProjection, projection)) {
                // Same type, add to current group
                currentGroup.add(msg);
            } else {
                // Different type, yield current group and start new one
                result.add(new MessageGroup(currentType, new ArrayList<>(currentGroup)));
                currentGroup.clear();
                currentGroup.add(msg);
                currentType = msgType;
            }
            currentProjection = projection;
        }

        // Add the last group
        if (!currentGroup.isEmpty()) {
            result.add(new MessageGroup(currentType, currentGroup));
        }

        return result;
    }

    /**
     * Format assistant message with tool calls.
     */
    private DashScopeMessage formatAssistantToolCall(Msg msg) {
        DashScopeMessage.Builder builder = DashScopeMessage.builder().role("assistant");

        List<ToolUseBlock> toolBlocks = msg.getContentBlocks(ToolUseBlock.class);
        if (!toolBlocks.isEmpty()) {
            builder.toolCalls(toolsHelper.convertToolCalls(toolBlocks));
            String textContent = messageConverter.extractTextContent(msg);
            builder.content(textContent.isEmpty() ? "" : textContent);
        } else {
            builder.content(messageConverter.extractTextContent(msg));
        }

        DashScopeMessage result = builder.build();
        messageConverter.applyCacheControlFromMetadata(msg, result);
        return result;
    }

    /**
     * Format tool result message.
     */
    private DashScopeMessage formatToolResult(Msg msg) {
        ToolResultBlock result = msg.getFirstContentBlock(ToolResultBlock.class);
        DashScopeMessage message;
        if (result != null) {
            message =
                    DashScopeMessage.builder()
                            .role("tool")
                            .toolCallId(result.getId())
                            .name(result.getName())
                            .content(convertToolResultToString(result.getOutput()))
                            .build();
        } else {
            message =
                    DashScopeMessage.builder()
                            .role("tool")
                            .toolCallId("tool_call_" + System.currentTimeMillis())
                            .content(messageConverter.extractTextContent(msg))
                            .build();
        }
        messageConverter.applyCacheControlFromMetadata(msg, message);
        return message;
    }

    private Boolean applyMergedCacheControlMetadata(
            List<Msg> messages, DashScopeMessage mergedMessage) {
        // A merged output has one content boundary, so the last explicit directive wins.
        boolean hasNonThinkingMessage = false;
        for (int i = messages.size() - 1; i >= 0; i--) {
            Msg message = messages.get(i);
            if (PromptCacheMetadata.isThinkingOnly(message.getContent())) {
                continue;
            }
            hasNonThinkingMessage = true;
            Boolean directive = DashScopeChatFormatter.cacheControlDirective(message);
            if (directive != null) {
                messageConverter.applyCacheControlFromMetadata(message, mergedMessage);
                return directive;
            }
        }
        return hasNonThinkingMessage ? null : Boolean.FALSE;
    }

    /**
     * Group type enum for sequential message grouping.
     */
    private enum GroupType {
        AGENT_MESSAGE,
        TOOL_SEQUENCE
    }

    /**
     * Helper class to hold a group of messages with their type.
     */
    private static class MessageGroup {
        final GroupType type;
        final List<Msg> messages;

        MessageGroup(GroupType type, List<Msg> messages) {
            this.type = type;
            this.messages = messages;
        }
    }
}
