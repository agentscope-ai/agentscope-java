/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * You may not use this file except in compliance with the License.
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
package io.agentscope.core.chat.completions.converter;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.chat.completions.model.ChatContentPart;
import io.agentscope.core.chat.completions.model.ChatMessage;
import io.agentscope.core.chat.completions.model.ToolCall;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.URLSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Service for converting ChatMessage DTOs to framework internal Msg objects.
 *
 * <p>This converter handles the transformation from HTTP request DTOs (with String roles) to
 * framework internal message objects (with MsgRole enum). Supported roles: user, assistant, system,
 * developer, tool. Developer messages are mapped to {@link MsgRole#SYSTEM}.
 *
 * <p>Extended support for:
 *
 * <ul>
 *   <li>Content given as an array of text and image parts
 *   <li>Tool calls in assistant messages (tool_calls field)
 *   <li>Tool results in tool messages (tool_call_id field)
 * </ul>
 *
 * <p>Remote image URL security: By default, remote HTTP(S) image URLs are rejected to prevent
 * server-side request forgery (SSRF) risks. Enable {@code allowRemoteImageUrls} only when the
 * endpoint is not exposed to untrusted clients, or when outbound network access is restricted by
 * infrastructure controls.
 */
public class ChatMessageConverter {

    private static final Logger log = LoggerFactory.getLogger(ChatMessageConverter.class);
    private static final ObjectMapper objectMapper = new ObjectMapper();

    private final boolean allowRemoteImageUrls;

    /**
     * Creates a converter with default security settings (remote image URLs disabled).
     */
    public ChatMessageConverter() {
        this(false);
    }

    /**
     * Creates a converter with explicit remote image URL policy.
     *
     * @param allowRemoteImageUrls Whether to accept remote HTTP(S) image URLs. When false
     *     (default), only inline base64 data URLs are accepted to prevent SSRF risks.
     */
    public ChatMessageConverter(boolean allowRemoteImageUrls) {
        this.allowRemoteImageUrls = allowRemoteImageUrls;
    }

    /**
     * Converts a list of {@link ChatMessage} DTOs to framework internal {@link Msg} objects,
     * supporting full conversation history including tool calls.
     *
     * <p>This method converts HTTP request DTOs (ChatMessage with String role) to framework
     * internal objects (Msg with MsgRole enum). Supported roles: user, assistant, system,
     * developer, tool.
     *
     * @param chatMessages The chat messages from the HTTP request to convert
     * @return A list of converted {@link Msg} objects; returns an empty list if input is null or
     *     empty
     * @throws IllegalArgumentException if an unsupported role is encountered in any message
     */
    public List<Msg> convertMessages(List<ChatMessage> chatMessages) {
        if (chatMessages == null || chatMessages.isEmpty()) {
            return List.of();
        }

        List<Msg> messages = new ArrayList<>(chatMessages.size());
        Map<String, String> toolNames = new HashMap<>();
        for (ChatMessage message : chatMessages) {
            if (message != null) {
                messages.add(convertMessage(message, toolNames));
            }
        }
        return messages;
    }

    /**
     * Convert a single ChatMessage to Msg.
     *
     * @param chatMsg The chat message to convert
     * @return The converted Msg object
     * @throws IllegalArgumentException if an unsupported role is encountered
     */
    private Msg convertMessage(ChatMessage chatMsg, Map<String, String> toolNames) {
        String roleStr = chatMsg.getRole();
        if (roleStr == null || roleStr.isBlank()) {
            log.warn("Message with null/empty role, defaulting to USER");
            roleStr = "user";
        }

        // Convert string role to enum
        MsgRole role = convertRole(roleStr);

        // Handle tool result messages specially
        if (role == MsgRole.TOOL) {
            return convertToolResultMessage(chatMsg, toolNames);
        }

        // Handle assistant messages with tool calls
        if (role == MsgRole.ASSISTANT
                && chatMsg.getToolCalls() != null
                && !chatMsg.getToolCalls().isEmpty()) {
            return convertAssistantWithToolCalls(chatMsg, toolNames);
        }

        // Regular message conversion
        if (chatMsg.getContentParts() != null) {
            if (role == MsgRole.SYSTEM && chatMsg.getContentParts().isEmpty()) {
                throw new IllegalArgumentException("system and developer messages require content");
            }
            return Msg.builder()
                    .role(role)
                    .content(toContentBlocks(chatMsg.getContentParts()))
                    .build();
        }

        String content = chatMsg.getContent();
        if (content == null) {
            if (role == MsgRole.SYSTEM) {
                throw new IllegalArgumentException("system and developer messages require content");
            }
            log.warn("Message with null content, using empty string");
            content = "";
        }

        return Msg.builder().role(role).content(TextBlock.builder().text(content).build()).build();
    }

    /**
     * Convert an assistant message with tool calls to Msg.
     *
     * @param chatMsg The assistant message containing tool calls
     * @return The converted Msg object with ToolUseBlocks
     */
    private Msg convertAssistantWithToolCalls(ChatMessage chatMsg, Map<String, String> toolNames) {
        List<ContentBlock> contentBlocks = new ArrayList<>();

        // Add the message content if present
        if (chatMsg.getContentParts() != null) {
            contentBlocks.addAll(toContentBlocks(chatMsg.getContentParts()));
        } else if (chatMsg.getContent() != null && !chatMsg.getContent().isEmpty()) {
            contentBlocks.add(TextBlock.builder().text(chatMsg.getContent()).build());
        }

        // Convert tool calls to ToolUseBlocks
        for (ToolCall toolCall : chatMsg.getToolCalls()) {
            if (toolCall == null || toolCall.getFunction() == null) {
                throw new IllegalArgumentException("Assistant tool call requires a function");
            }
            requireNonBlank(toolCall.getId(), "tool_calls[].id");
            requireNonBlank(toolCall.getFunction().getName(), "tool_calls[].function.name");
            toolNames.put(toolCall.getId(), toolCall.getFunction().getName());
            Map<String, Object> input = parseArguments(toolCall.getFunction().getArguments());
            contentBlocks.add(
                    ToolUseBlock.builder()
                            .id(toolCall.getId())
                            .name(toolCall.getFunction().getName())
                            .input(input)
                            .build());
        }

        return Msg.builder()
                .role(MsgRole.ASSISTANT)
                .content(contentBlocks.toArray(new ContentBlock[0]))
                .build();
    }

    /**
     * Convert a tool result message to Msg.
     *
     * @param chatMsg The tool result message
     * @return The converted Msg object with ToolResultBlock
     */
    private Msg convertToolResultMessage(ChatMessage chatMsg, Map<String, String> toolNames) {
        String toolCallId = chatMsg.getToolCallId();
        requireNonBlank(toolCallId, "tool_call_id");
        String name = chatMsg.getName() != null ? chatMsg.getName() : toolNames.get(toolCallId);
        String content = chatMsg.getContent() != null ? chatMsg.getContent() : "";

        // ToolResultBlock.output is List<ContentBlock>: map the content parts, or wrap the text in
        // a TextBlock
        List<ContentBlock> output =
                chatMsg.getContentParts() != null
                        ? toContentBlocks(chatMsg.getContentParts())
                        : List.of(TextBlock.builder().text(content).build());
        ToolResultBlock resultBlock = new ToolResultBlock(toolCallId, name, output);

        return Msg.builder().role(MsgRole.TOOL).content(resultBlock).build();
    }

    private static void requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
    }

    /**
     * Convert the parts of an array content to content blocks, keeping their order. The parts were
     * validated when the request was deserialized.
     *
     * @param parts The content parts of a message
     * @return One content block per part
     */
    private List<ContentBlock> toContentBlocks(List<ChatContentPart> parts) {
        return parts.stream().map(this::toContentBlock).toList();
    }

    private ContentBlock toContentBlock(ChatContentPart part) {
        if (part instanceof ChatContentPart.Text text) {
            return TextBlock.builder().text(text.text()).build();
        }
        if (part instanceof ChatContentPart.RemoteImage image) {
            if (!allowRemoteImageUrls) {
                throw new IllegalArgumentException(
                        "Remote image URLs are disabled by default to prevent SSRF. Enable"
                            + " allowRemoteImageUrls explicitly or use inline base64 data URLs.");
            }
            return new ImageBlock(new URLSource(image.url()));
        }
        if (part instanceof ChatContentPart.InlineImage image) {
            return new ImageBlock(new Base64Source(image.mediaType(), image.data()));
        }
        throw new IllegalStateException("Unhandled content part type: " + part.getClass());
    }

    /**
     * Parse JSON arguments string to Map.
     *
     * @param arguments JSON string of arguments
     * @return Parsed Map, or empty map if parsing fails
     */
    private Map<String, Object> parseArguments(String arguments) {
        if (arguments == null || arguments.isEmpty()) {
            return Map.of();
        }

        try {
            return objectMapper.readValue(arguments, new TypeReference<Map<String, Object>>() {});
        } catch (JsonProcessingException e) {
            log.warn("Failed to parse tool arguments: {}", e.getMessage());
            return Map.of();
        }
    }

    /**
     * Convert string role to MsgRole enum.
     *
     * @param roleStr The role string (case-insensitive)
     * @return The corresponding MsgRole enum value
     * @throws IllegalArgumentException if the role is not supported
     */
    private MsgRole convertRole(String roleStr) {
        return switch (roleStr.toLowerCase(Locale.ROOT)) {
            case "user" -> MsgRole.USER;
            case "assistant" -> MsgRole.ASSISTANT;
            case "system", "developer" -> MsgRole.SYSTEM;
            case "tool" -> MsgRole.TOOL;
            default -> {
                log.error(
                        "Unknown message role: '{}'. Supported roles: user, assistant, system,"
                                + " developer, tool",
                        roleStr);
                throw new IllegalArgumentException(
                        String.format(
                                "Unknown message role: '%s'. Supported roles: user, assistant,"
                                        + " system, developer, tool",
                                roleStr));
            }
        };
    }
}
