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
package io.agentscope.core.chat.completions.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Chat message representation for the Chat Completions API.
 *
 * <p>This DTO is compatible with OpenAI's chat message format and supports:
 *
 * <ul>
 *   <li>Basic text messages (user, assistant, system)
 *   <li>Content given as an array of text and image parts (see {@link ChatContentPart})
 *   <li>Tool call requests (assistant messages with tool_calls)
 *   <li>Tool results (tool messages with tool_call_id)
 * </ul>
 *
 * <p>Example formats:
 *
 * <pre>{@code
 * // User message
 * {"role": "user", "content": "Hello"}
 *
 * // User message with content parts
 * {
 *   "role": "user",
 *   "content": [
 *     {"type": "text", "text": "What is in this image?"},
 *     {"type": "image_url", "image_url": {"url": "https://example.com/cat.png"}}
 *   ]
 * }
 *
 * // Assistant message with tool call
 * {
 *   "role": "assistant",
 *   "content": "Let me check the weather",
 *   "tool_calls": [{
 *     "id": "call_abc",
 *     "type": "function",
 *     "function": {"name": "get_weather", "arguments": "{\"city\":\"Hangzhou\"}"}
 *   }]
 * }
 *
 * // Tool result message
 * {"role": "tool", "tool_call_id": "call_abc", "content": "{\"temp\": 25}"}
 * }</pre>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ChatMessage {

    private static final String CONTENT_FIELD = "content";
    private static final String PART_TYPE_FIELD = "type";
    private static final String TEXT_PART_TYPE = "text";
    private static final String IMAGE_URL_PART_TYPE = "image_url";
    private static final String TEXT_FIELD = "text";
    private static final String IMAGE_URL_FIELD = "image_url";
    private static final String URL_FIELD = "url";
    private static final String HTTP_URL_PREFIX = "http://";
    private static final String HTTPS_URL_PREFIX = "https://";

    /** Matches {@code data:<media-type>;base64,<data>}, capturing the media type and the data. */
    private static final Pattern BASE64_DATA_URL = Pattern.compile("^data:([^;,]+);base64,(.+)$");

    /** Joins the text parts of an array content into the value returned by {@link #getContent()}. */
    private static final String TEXT_PART_SEPARATOR = "\n";

    private String role;

    private String content;

    /** Parts of an array content; {@code null} when the content was given as a string. */
    private List<ChatContentPart> contentParts;

    /** Tool calls made by the assistant (only for assistant role). */
    @JsonProperty("tool_calls")
    private List<ToolCall> toolCalls;

    /** ID of the tool call this message is responding to (only for tool role). */
    @JsonProperty("tool_call_id")
    private String toolCallId;

    /** Name of the tool (only for tool role). */
    private String name;

    /** Default constructor for deserialization. */
    public ChatMessage() {}

    /**
     * Creates a simple text message.
     *
     * <p>JSON binding does not use this constructor. The build keeps parameter names, from which
     * Jackson 3 would select it as a creator and bind {@code content} as a string only, rejecting
     * the array form of {@code content}.
     *
     * @param role Message role (user, assistant, system, developer, tool)
     * @param content Message content
     */
    @JsonCreator(mode = JsonCreator.Mode.DISABLED)
    public ChatMessage(String role, String content) {
        this.role = role;
        this.content = content;
    }

    /**
     * Creates an assistant message with tool calls.
     *
     * @param content Optional text content
     * @param toolCalls List of tool calls
     * @return New ChatMessage instance
     */
    public static ChatMessage assistantWithToolCalls(String content, List<ToolCall> toolCalls) {
        ChatMessage msg = new ChatMessage("assistant", content);
        msg.setToolCalls(toolCalls);
        return msg;
    }

    /**
     * Creates a tool result message.
     *
     * @param toolCallId ID of the tool call being responded to
     * @param name Name of the tool
     * @param content Tool execution result
     * @return New ChatMessage instance
     */
    public static ChatMessage toolResult(String toolCallId, String name, String content) {
        ChatMessage msg = new ChatMessage("tool", content);
        msg.setToolCallId(toolCallId);
        msg.setName(name);
        return msg;
    }

    public String getRole() {
        return role;
    }

    public void setRole(String role) {
        this.role = role;
    }

    /**
     * Returns the text of this message. When the content was given as an array of parts, this is
     * the text of its text parts joined by line breaks; {@link #getContentParts()} returns every
     * part.
     *
     * @return the message text
     */
    public String getContent() {
        return content;
    }

    /**
     * Sets the content as a string, replacing any parts read from an array content.
     *
     * @param content the message text
     */
    public void setContent(String content) {
        this.content = content;
        this.contentParts = null;
    }

    /**
     * Returns the parts of a content given as an array, the form OpenAI clients use for
     * multimodal input.
     *
     * @return the parts in request order, or {@code null} when the content was given as a string
     */
    @JsonIgnore
    public List<ChatContentPart> getContentParts() {
        return contentParts;
    }

    /**
     * Reads the {@code content} field, which the OpenAI API allows to be a string or an array of
     * content parts.
     *
     * <p>The parameter is an {@code Object} so that Jackson 2 and Jackson 3 both pass the plain
     * JSON value (string, list or null) without a version-specific API.
     *
     * @param rawContent the JSON value of {@code content}
     * @throws IllegalArgumentException if the value or one of its parts is not supported
     */
    @JsonSetter(CONTENT_FIELD)
    private void readContent(Object rawContent) {
        if (rawContent == null || rawContent instanceof String) {
            setContent((String) rawContent);
            return;
        }
        if (!(rawContent instanceof List<?> rawParts)) {
            throw new IllegalArgumentException(
                    "content must be a string or an array of content parts");
        }
        List<ChatContentPart> parts = rawParts.stream().map(ChatMessage::parseContentPart).toList();
        this.content =
                parts.stream()
                        .filter(ChatContentPart.Text.class::isInstance)
                        .map(ChatContentPart.Text.class::cast)
                        .map(ChatContentPart.Text::text)
                        .collect(Collectors.joining(TEXT_PART_SEPARATOR));
        this.contentParts = parts;
    }

    private static ChatContentPart parseContentPart(Object rawPart) {
        if (!(rawPart instanceof Map<?, ?> part)) {
            throw new IllegalArgumentException("content part must be a JSON object");
        }
        Object type = part.get(PART_TYPE_FIELD);
        if (TEXT_PART_TYPE.equals(type)) {
            if (!(part.get(TEXT_FIELD) instanceof String text)) {
                throw new IllegalArgumentException(
                        "text content part requires a string 'text' field");
            }
            return new ChatContentPart.Text(text);
        }
        if (IMAGE_URL_PART_TYPE.equals(type)) {
            return parseImageUrl(part.get(IMAGE_URL_FIELD));
        }
        throw new IllegalArgumentException(
                String.format(
                        "Unsupported content part type '%s'. Supported types: %s, %s",
                        type, TEXT_PART_TYPE, IMAGE_URL_PART_TYPE));
    }

    /**
     * Accepts only http(s) URLs and base64 data URLs. Several AgentScope model formatters read a
     * URL source that holds a local path or a {@code file:} URL from the local file system, so
     * passing such a URL through would let a client make the server read its own files.
     */
    private static ChatContentPart parseImageUrl(Object rawImageUrl) {
        if (!(rawImageUrl instanceof Map<?, ?> imageUrl)
                || !(imageUrl.get(URL_FIELD) instanceof String url)) {
            throw new IllegalArgumentException(
                    "image_url content part requires an 'image_url' object with a string 'url'"
                            + " field");
        }
        if (url.startsWith(HTTP_URL_PREFIX) || url.startsWith(HTTPS_URL_PREFIX)) {
            return new ChatContentPart.RemoteImage(url);
        }
        Matcher dataUrl = BASE64_DATA_URL.matcher(url);
        if (dataUrl.matches()) {
            return new ChatContentPart.InlineImage(dataUrl.group(1), dataUrl.group(2));
        }
        throw new IllegalArgumentException(
                "image_url.url must be an http(s) URL or a base64 data URL"
                        + " (data:<media-type>;base64,<data>)");
    }

    public List<ToolCall> getToolCalls() {
        return toolCalls;
    }

    public void setToolCalls(List<ToolCall> toolCalls) {
        this.toolCalls = toolCalls;
    }

    public String getToolCallId() {
        return toolCallId;
    }

    public void setToolCallId(String toolCallId) {
        this.toolCallId = toolCallId;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }
}
