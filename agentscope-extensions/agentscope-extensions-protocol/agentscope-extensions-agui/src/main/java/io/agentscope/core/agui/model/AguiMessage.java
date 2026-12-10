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
package io.agentscope.core.agui.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Represents a message in the AG-UI protocol.
 *
 * <p>Messages are the primary communication unit in the AG-UI protocol.
 * They contain content, role information, and optionally tool calls or tool call IDs.
 *
 * <p>Message roles:
 * <ul>
 *   <li>user - Messages from the user</li>
 *   <li>assistant - Messages from the AI assistant</li>
 *   <li>system - System instructions</li>
 *   <li>tool - Tool execution results</li>
 *   <li>reasoning - Assistant reasoning or thinking content</li>
 * </ul>
 *
 * <p>The {@code content} field uses {@link MessageContent}, a type-safe sealed union
 * that can represent either plain text or a list of structured {@link InputContent}
 * parts (text, image, audio, video, document).
 *
 * <p>The optional {@code name} field carries the message sender's name, per the AG-UI
 * protocol's {@code BaseMessage.name}; it is {@code null} when the peer does not send one.
 */
public class AguiMessage {

    private final String id;
    private final String role;
    private final String name;
    private final MessageContent content;
    private final List<AguiToolCall> toolCalls;
    private final String toolCallId;
    private final String error;
    private final String status;

    /**
     * Creates a new AguiMessage without an error payload.
     *
     * @param id The unique message ID
     * @param role The message role (user, assistant, system, tool)
     * @param content The message content (plain text or structured blocks), may be null
     * @param toolCalls Tool calls for assistant messages (optional)
     * @param toolCallId Tool call ID for tool messages (optional)
     */
    public AguiMessage(
            String id,
            String role,
            MessageContent content,
            List<AguiToolCall> toolCalls,
            String toolCallId) {
        this(id, role, null, content, toolCalls, toolCallId, null, null);
    }

    /**
     * Creates a message with the legacy six-argument extension. Recognized tool-result state
     * values are retained as {@code status}; other values are retained as {@code error} for
     * compatibility with the AG-UI error extension.
     */
    public AguiMessage(
            String id,
            String role,
            MessageContent content,
            List<AguiToolCall> toolCalls,
            String toolCallId,
            String extension) {
        this(
                id,
                role,
                null,
                content,
                toolCalls,
                toolCallId,
                isToolResultStatus(extension) ? null : extension,
                isToolResultStatus(extension) ? extension : null);
    }

    /**
     * Creates a new AguiMessage without a sender name.
     *
     * @param id The unique message ID
     * @param role The message role (user, assistant, system, tool, reasoning)
     * @param content The message content (plain text or structured blocks), may be null
     * @param toolCalls Tool calls for assistant messages (optional)
     * @param toolCallId Tool call ID for tool messages (optional)
     * @param error The error a frontend tool reported, per the AG-UI protocol's {@code error}
     *     field on tool messages; may be null
     * @param status Optional tool-result status extension; may be null
     */
    public AguiMessage(
            String id,
            String role,
            MessageContent content,
            List<AguiToolCall> toolCalls,
            String toolCallId,
            String error,
            String status) {
        this(id, role, null, content, toolCalls, toolCallId, error, status);
    }

    /**
     * Creates a new AguiMessage with a sender name and no tool-result status.
     *
     * @param id The unique message ID
     * @param role The message role (user, assistant, system, tool, reasoning)
     * @param name The message sender's name, per the AG-UI protocol's optional {@code name}
     *     field; may be null
     * @param content The message content (plain text or structured blocks), may be null
     * @param toolCalls Tool calls for assistant messages (optional)
     * @param toolCallId Tool call ID for tool messages (optional)
     * @param error The error a frontend tool reported, per the AG-UI protocol's {@code error}
     *     field on tool messages; may be null
     */
    public AguiMessage(
            String id,
            String role,
            String name,
            MessageContent content,
            List<AguiToolCall> toolCalls,
            String toolCallId,
            String error) {
        this(id, role, name, content, toolCalls, toolCallId, error, null);
    }

    /**
     * Creates a new AguiMessage.
     *
     * @param id The unique message ID
     * @param role The message role (user, assistant, system, tool, reasoning)
     * @param name The message sender's name, per the AG-UI protocol's optional {@code name}
     *     field; may be null
     * @param content The message content (plain text or structured blocks), may be null
     * @param toolCalls Tool calls for assistant messages (optional)
     * @param toolCallId Tool call ID for tool messages (optional)
     * @param error The error a frontend tool reported, per the AG-UI protocol's {@code error}
     *     field on tool messages; may be null
     * @param status Optional tool-result status extension; may be null
     */
    @JsonCreator
    public AguiMessage(
            @JsonProperty("id") String id,
            @JsonProperty("role") String role,
            @JsonProperty("name") String name,
            @JsonProperty("content") MessageContent content,
            @JsonProperty("toolCalls") List<AguiToolCall> toolCalls,
            @JsonProperty("toolCallId") String toolCallId,
            @JsonProperty("error") String error,
            @JsonProperty("status") String status) {
        this.id = Objects.requireNonNull(id, "id cannot be null");
        this.role = Objects.requireNonNull(role, "role cannot be null");
        this.name = name;
        this.content = content;
        this.toolCalls =
                toolCalls != null
                        ? Collections.unmodifiableList(toolCalls)
                        : Collections.emptyList();
        this.toolCallId = toolCallId;
        this.error = error;
        this.status = status;
    }

    /**
     * Creates a simple user message with plain text content.
     *
     * @param id The message ID
     * @param content The message content as plain text
     * @return A new user message
     */
    public static AguiMessage userMessage(String id, String content) {
        return new AguiMessage(id, "user", wrapText(content), null, null);
    }

    /**
     * Creates a simple user message with plain text content and a sender name.
     *
     * @param id The message ID
     * @param content The message content as plain text
     * @param name The message sender's name, may be null
     * @return A new user message
     */
    public static AguiMessage userMessage(String id, String content, String name) {
        return new AguiMessage(id, "user", name, wrapText(content), null, null, null);
    }

    /**
     * Creates a user message with structured content blocks.
     *
     * @param id The message ID
     * @param blocks The structured content parts
     * @return A new user message
     */
    public static AguiMessage userMessage(String id, List<InputContent> blocks) {
        return new AguiMessage(id, "user", new MessageContent.Blocks(blocks), null, null);
    }

    /**
     * Creates a user message with structured content blocks and a sender name.
     *
     * @param id The message ID
     * @param blocks The structured content parts
     * @param name The message sender's name, may be null
     * @return A new user message
     */
    public static AguiMessage userMessage(String id, List<InputContent> blocks, String name) {
        return new AguiMessage(
                id, "user", name, new MessageContent.Blocks(blocks), null, null, null);
    }

    /**
     * Creates a simple assistant message.
     *
     * @param id The message ID
     * @param content The message content as plain text
     * @return A new assistant message
     */
    public static AguiMessage assistantMessage(String id, String content) {
        return new AguiMessage(id, "assistant", wrapText(content), null, null);
    }

    /**
     * Creates a simple assistant message with a sender name.
     *
     * @param id The message ID
     * @param content The message content as plain text
     * @param name The message sender's name, may be null
     * @return A new assistant message
     */
    public static AguiMessage assistantMessage(String id, String content, String name) {
        return new AguiMessage(id, "assistant", name, wrapText(content), null, null, null);
    }

    /**
     * Creates a system message.
     *
     * @param id The message ID
     * @param content The message content as plain text
     * @return A new system message
     */
    public static AguiMessage systemMessage(String id, String content) {
        return new AguiMessage(id, "system", wrapText(content), null, null);
    }

    /**
     * Creates a system message with a sender name.
     *
     * @param id The message ID
     * @param content The message content as plain text
     * @param name The message sender's name, may be null
     * @return A new system message
     */
    public static AguiMessage systemMessage(String id, String content, String name) {
        return new AguiMessage(id, "system", name, wrapText(content), null, null, null);
    }

    /**
     * Creates a tool result message.
     *
     * @param id The message ID
     * @param toolCallId The ID of the tool call this is responding to
     * @param content The tool result content as plain text
     * @return A new tool message
     */
    public static AguiMessage toolMessage(String id, String toolCallId, String content) {
        return new AguiMessage(id, "tool", wrapText(content), null, toolCallId);
    }

    /**
     * Creates a tool result message that reports a frontend tool failure.
     *
     * @param id The message ID
     * @param toolCallId The ID of the tool call this is responding to
     * @param content The tool result content as plain text
     * @param error The error reported by the frontend tool
     * @return A new tool message
     */
    public static AguiMessage toolMessage(
            String id, String toolCallId, String content, String error) {
        return new AguiMessage(id, "tool", wrapText(content), null, toolCallId, error, null);
    }

    /**
     * Creates a tool result message with a sender name.
     *
     * @param id The message ID
     * @param toolCallId The ID of the tool call this is responding to
     * @param content The tool result content as plain text
     * @param error The error reported by the frontend tool, may be null
     * @param name The message sender's name, may be null
     * @return A new tool message
     */
    public static AguiMessage toolMessage(
            String id, String toolCallId, String content, String error, String name) {
        return new AguiMessage(id, "tool", name, wrapText(content), null, toolCallId, error);
    }

    /**
     * Creates a reasoning message.
     *
     * @param id The message ID
     * @param content The reasoning content as plain text
     * @return A new reasoning message
     */
    public static AguiMessage reasoningMessage(String id, String content) {
        return new AguiMessage(id, "reasoning", wrapText(content), null, null);
    }

    /**
     * Creates a reasoning message with a sender name.
     *
     * @param id The message ID
     * @param content The reasoning content as plain text
     * @param name The message sender's name, may be null
     * @return A new reasoning message
     */
    public static AguiMessage reasoningMessage(String id, String content, String name) {
        return new AguiMessage(id, "reasoning", name, wrapText(content), null, null, null);
    }

    /**
     * Creates a message with plain text content, supporting a custom role, tool calls, and
     * tool call ID. This is the full-parameter convenience factory for text-based messages.
     *
     * @param id The message ID
     * @param role The message role (user, assistant, system, tool)
     * @param text The message content as plain text, may be null
     * @param toolCalls Tool calls for assistant messages (optional)
     * @param toolCallId Tool call ID for tool messages (optional)
     * @return A new message
     */
    public static AguiMessage textMessage(
            String id, String role, String text, List<AguiToolCall> toolCalls, String toolCallId) {
        return new AguiMessage(id, role, wrapText(text), toolCalls, toolCallId);
    }

    /**
     * Creates a message with structured content blocks, supporting a custom role, tool calls,
     * and tool call ID. This is the full-parameter convenience factory for blocks-based messages.
     *
     * @param id The message ID
     * @param role The message role (user, assistant, system, tool)
     * @param blocks The structured content parts
     * @param toolCalls Tool calls for assistant messages (optional)
     * @param toolCallId Tool call ID for tool messages (optional)
     * @return A new message
     */
    public static AguiMessage blocksMessage(
            String id,
            String role,
            List<InputContent> blocks,
            List<AguiToolCall> toolCalls,
            String toolCallId) {
        return new AguiMessage(id, role, new MessageContent.Blocks(blocks), toolCalls, toolCallId);
    }

    /**
     * Wraps a plain text string into a {@link MessageContent.Text}, or returns null.
     *
     * @param text the text to wrap, may be null
     * @return a {@code MessageContent.Text} or null if text is null
     */
    private static MessageContent wrapText(String text) {
        return text != null ? new MessageContent.Text(text) : null;
    }

    private static boolean isToolResultStatus(String value) {
        if (value == null) {
            return false;
        }
        return switch (value.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "success", "error", "interrupted", "denied", "running", "suspended" -> true;
            default -> false;
        };
    }

    /**
     * Get the message ID.
     *
     * @return The message ID
     */
    public String getId() {
        return id;
    }

    /**
     * Get the message role.
     *
     * @return The role (user, assistant, system, tool, reasoning)
     */
    public String getRole() {
        return role;
    }

    /**
     * Get the message sender's name, per the AG-UI protocol's optional {@code name} field.
     *
     * @return The sender name, or null if not set
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getName() {
        return name;
    }

    /**
     * Get the message content as a type-safe {@link MessageContent}.
     *
     * @return The content, may be null
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public MessageContent getContent() {
        return content;
    }

    /**
     * Get the plain text content if the content is a {@link MessageContent.Text}.
     *
     * <p>This is a convenience method for the common case where content is plain text.
     * If the content is structured blocks or null, this returns null.
     *
     * @return The text value, or null if content is not plain text
     */
    @JsonIgnore
    public String getTextContent() {
        if (content instanceof MessageContent.Text text) {
            return text.value();
        }
        return null;
    }

    /**
     * Check if this message has structured content blocks.
     *
     * @return true if the content is a {@link MessageContent.Blocks}
     */
    public boolean hasBlocks() {
        return content instanceof MessageContent.Blocks;
    }

    /**
     * Get the tool calls (for assistant messages).
     *
     * @return The tool calls as an immutable list, empty if none
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public List<AguiToolCall> getToolCalls() {
        return toolCalls;
    }

    /**
     * Get the tool call ID (for tool messages).
     *
     * @return The tool call ID, or null if not a tool message
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getToolCallId() {
        return toolCallId;
    }

    /**
     * Get the error a frontend tool reported, per the AG-UI protocol's {@code error} field.
     *
     * @return The error message, or null if no error was reported
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getError() {
        return error;
    }

    /** @return optional tool-result status, or null when omitted by the client */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getStatus() {
        return status;
    }

    /**
     * Check if this is a user message.
     *
     * @return true if role is "user"
     */
    @JsonIgnore
    public boolean isUserMessage() {
        return "user".equalsIgnoreCase(role);
    }

    /**
     * Check if this is an assistant message.
     *
     * @return true if role is "assistant"
     */
    @JsonIgnore
    public boolean isAssistantMessage() {
        return "assistant".equalsIgnoreCase(role);
    }

    /**
     * Check if this is a system message.
     *
     * @return true if role is "system"
     */
    @JsonIgnore
    public boolean isSystemMessage() {
        return "system".equalsIgnoreCase(role);
    }

    /**
     * Check if this is a tool message.
     *
     * @return true if role is "tool"
     */
    @JsonIgnore
    public boolean isToolMessage() {
        return "tool".equalsIgnoreCase(role);
    }

    /**
     * Check if this is a reasoning message.
     *
     * @return true if role is "reasoning"
     */
    @JsonIgnore
    public boolean isReasoningMessage() {
        return "reasoning".equalsIgnoreCase(role);
    }

    /**
     * Check if this message has tool calls.
     *
     * @return true if tool calls are present
     */
    public boolean hasToolCalls() {
        return toolCalls != null && !toolCalls.isEmpty();
    }

    @Override
    public String toString() {
        return "AguiMessage{id='"
                + id
                + "', role='"
                + role
                + "', name='"
                + name
                + "', content="
                + content
                + ", toolCalls="
                + toolCalls
                + ", toolCallId='"
                + toolCallId
                + "', error='"
                + error
                + "', status='"
                + status
                + "'}";
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        AguiMessage that = (AguiMessage) o;
        return Objects.equals(id, that.id)
                && Objects.equals(role, that.role)
                && Objects.equals(name, that.name)
                && Objects.equals(content, that.content)
                && Objects.equals(toolCalls, that.toolCalls)
                && Objects.equals(toolCallId, that.toolCallId)
                && Objects.equals(error, that.error)
                && Objects.equals(status, that.status);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, role, name, content, toolCalls, toolCallId, error, status);
    }
}
