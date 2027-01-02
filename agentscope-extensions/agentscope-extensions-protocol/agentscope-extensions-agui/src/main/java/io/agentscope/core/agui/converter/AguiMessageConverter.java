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
package io.agentscope.core.agui.converter;

import static io.agentscope.core.agui.AguiInterruptConstants.INTERRUPT_KIND_PERMISSION_CONFIRM;
import static io.agentscope.core.agui.AguiInterruptConstants.METADATA_AGENTSCOPE_INTERRUPT_KIND;
import static io.agentscope.core.agui.AguiInterruptConstants.METADATA_TOOL_CONTENT;
import static io.agentscope.core.agui.AguiInterruptConstants.METADATA_TOOL_INPUT;
import static io.agentscope.core.agui.AguiInterruptConstants.METADATA_TOOL_NAME;
import static io.agentscope.core.agui.AguiInterruptConstants.TOOL_CALL_INTERRUPT_REASON;

import com.fasterxml.jackson.core.type.TypeReference;
import io.agentscope.core.agui.event.AguiEvent;
import io.agentscope.core.agui.model.AguiFunctionCall;
import io.agentscope.core.agui.model.AguiMessage;
import io.agentscope.core.agui.model.AguiResume;
import io.agentscope.core.agui.model.AguiToolCall;
import io.agentscope.core.agui.model.AudioInputContent;
import io.agentscope.core.agui.model.DocumentInputContent;
import io.agentscope.core.agui.model.ImageInputContent;
import io.agentscope.core.agui.model.InputContent;
import io.agentscope.core.agui.model.InputContentDataSource;
import io.agentscope.core.agui.model.InputContentFileSource;
import io.agentscope.core.agui.model.InputContentSource;
import io.agentscope.core.agui.model.InputContentUrlSource;
import io.agentscope.core.agui.model.MessageContent;
import io.agentscope.core.agui.model.RunAgentInput;
import io.agentscope.core.agui.model.TextInputContent;
import io.agentscope.core.agui.model.VideoInputContent;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.formatter.DocumentReferenceRenderer;
import io.agentscope.core.formatter.MediaUtils;
import io.agentscope.core.message.AudioBlock;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.FileIdSource;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.Source;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.message.VideoBlock;
import io.agentscope.core.util.JsonException;
import io.agentscope.core.util.JsonUtils;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Converter between AG-UI messages and AgentScope messages.
 *
 * <p>This class handles the bidirectional conversion between the AG-UI protocol's
 * message format and AgentScope's internal message format.
 */
public class AguiMessageConverter {

    private static final Logger logger = LoggerFactory.getLogger(AguiMessageConverter.class);

    /** AG-UI resume payload key: user approved the tool call. */
    private static final String RESUME_PAYLOAD_APPROVED = "approved";

    /** AG-UI resume payload key: full replacement tool arguments. */
    private static final String RESUME_PAYLOAD_EDITED_ARGS = "editedArgs";

    /** AG-UI resume payload key: optional reason supplied when denying the tool call. */
    private static final String RESUME_PAYLOAD_REASON = "reason";

    /** Provider name for a protocol file handle that arrived without one. */
    private static final String AGUI_FILE_PROVIDER = "agui";

    /**
     * Creates a new AguiMessageConverter
     */
    public AguiMessageConverter() {}

    /**
     * Convert an AgentScope message to an AG-UI message.
     *
     * @param msg The AgentScope message to convert
     * @return The converted AG-UI message
     * @deprecated Use {@link #toAguiMessages(Msg)} instead. The list-returning method preserves
     *     mixed reasoning content and expands multiple tool results without throwing.
     */
    @Deprecated
    public AguiMessage toAguiMessage(Msg msg) {
        List<AguiMessage> messages = toAguiMessages(msg);
        if (messages.size() != 1) {
            throw new IllegalArgumentException(
                    "A message that converts to multiple AG-UI messages must be converted with"
                            + " toAguiMessages(Msg)");
        }
        return messages.get(0);
    }

    /**
     * Convert an AgentScope message to one or more AG-UI messages.
     *
     * <p>A message mixing {@link ThinkingBlock} with other content is split into a reasoning
     * message and the remaining content. A TOOL message with tool results is expanded into one
     * AG-UI tool message per result, preserving each result's {@code toolCallId}, content, and
     * error state.
     *
     * <p>Each generated AG-UI message receives a unique ID in the format
     * {@code agui::sourceId::uuid}, where {@code uuid} is a random UUID without hyphens. After the
     * prefix, the source ID is everything before the last {@code ::}. An ID that already carries
     * the prefix is reused, so repeated conversions do not append another marker.
     *
     * @param msg The AgentScope message to convert
     * @return The converted AG-UI messages, never empty
     */
    public List<AguiMessage> toAguiMessages(Msg msg) {
        return buildAguiMessages(msg);
    }

    /** Build reasoning, standard content, and expanded tool-result messages together. */
    private List<AguiMessage> buildAguiMessages(Msg msg) {
        if (msg.getRole() == MsgRole.TOOL) {
            List<ToolResultBlock> toolResults = msg.getContentBlocks(ToolResultBlock.class);
            if (!toolResults.isEmpty()) {
                List<AguiMessage> messages = new ArrayList<>();
                for (ToolResultBlock toolResult : toolResults) {
                    messages.add(toolResultMessage(msg, toolResult));
                }
                return List.copyOf(messages);
            }
        }
        String role = convertRole(msg.getRole());
        StringBuilder content = new StringBuilder();
        StringBuilder reasoningContent = new StringBuilder();
        List<InputContent> inputContents = new ArrayList<>();
        List<AguiToolCall> toolCalls = new ArrayList<>();
        String toolCallId = null;
        String error = null;
        boolean toolMessage = msg.getRole() == MsgRole.TOOL;
        boolean structuredContentAllowed =
                msg.getRole() == MsgRole.USER || msg.getRole() == MsgRole.TOOL;

        for (ContentBlock block : msg.getContent()) {
            if (block instanceof ThinkingBlock tb) {
                appendContent(reasoningContent, tb.getThinking());
            } else if (block instanceof TextBlock tb) {
                appendContent(content, tb.getText());
            } else if (block instanceof ToolUseBlock tub) {
                toolCalls.add(toAguiToolCall(tub));
            } else if (block instanceof ToolResultBlock trb) {
                toolCallId = trb.getId();
                if (toolMessage && trb.getState() == ToolResultState.ERROR) {
                    error = toolResultText(trb);
                }
                appendContent(content, toolResultText(trb));
            } else if (block instanceof ImageBlock ib) {
                if (structuredContentAllowed) {
                    addMediaInputContent(inputContents, ib.getSource(), ImageInputContent::new);
                } else {
                    appendContent(content, mediaReference("image", ib.getSource()));
                }
            } else if (block instanceof AudioBlock ab) {
                if (structuredContentAllowed) {
                    addMediaInputContent(inputContents, ab.getSource(), AudioInputContent::new);
                } else {
                    appendContent(content, mediaReference("audio", ab.getSource()));
                }
            } else if (block instanceof VideoBlock vb) {
                if (structuredContentAllowed) {
                    addMediaInputContent(inputContents, vb.getSource(), VideoInputContent::new);
                } else {
                    appendContent(content, mediaReference("video", vb.getSource()));
                }
            } else if (block instanceof DataBlock db) {
                if (structuredContentAllowed) {
                    InputContent inputContent = dataBlockInputContent(db.getSource());
                    if (inputContent != null) {
                        inputContents.add(inputContent);
                    }
                } else {
                    appendContent(content, mediaReference("data", db.getSource()));
                }
            } else if (block instanceof DocumentBlock db) {
                if (structuredContentAllowed) {
                    InputContent attachment = toDocumentInputContent(db);
                    if (attachment != null) {
                        inputContents.add(attachment);
                    } else {
                        appendContent(content, DocumentReferenceRenderer.render(db));
                    }
                } else {
                    appendContent(content, DocumentReferenceRenderer.render(db));
                }
            }
        }

        List<AguiMessage> messages = new ArrayList<>();
        if (reasoningContent.length() > 0) {
            messages.add(
                    AguiMessage.reasoningMessage(
                            generatedMessageId(msg), reasoningContent.toString(), msg.getName()));
            if (content.length() == 0
                    && inputContents.isEmpty()
                    && toolCalls.isEmpty()
                    && toolCallId == null) {
                return List.copyOf(messages);
            }
        }

        // The protocol lists `content` as required on a tool message and does not accept null
        String contentText = content.toString();
        MessageContent wireContent;
        if (inputContents.isEmpty()) {
            wireContent =
                    contentText.isEmpty() && !toolMessage
                            ? null
                            : new MessageContent.Text(contentText);
        } else {
            if (!contentText.isEmpty() || toolMessage) {
                inputContents.add(new TextInputContent(contentText));
            }
            wireContent = new MessageContent.Blocks(inputContents);
        }
        messages.add(
                new AguiMessage(
                        generatedMessageId(msg),
                        role,
                        msg.getName(),
                        wireContent,
                        toolCalls.isEmpty() ? null : toolCalls,
                        toolCallId,
                        error));
        return List.copyOf(messages);
    }

    /**
     * Maps a document block onto the AG-UI content model.
     *
     * <p>The protocol can carry a URL source, inline data, or a provider file handle. {@code null}
     * tells the caller to fall back to a text reference.
     *
     * @param block document block
     * @return AG-UI content part, or {@code null} when the source cannot be expressed
     */
    private static InputContent toDocumentInputContent(DocumentBlock block) {
        Source source = block.getSource();
        Map<String, Object> metadata = block.getMetadata();
        String name = block.getName();
        if (source instanceof URLSource url) {
            String mimeType = block.getMimeType() != null ? block.getMimeType() : url.getMimeType();
            return new DocumentInputContent(
                    block.getId(), new InputContentUrlSource(url.getUrl(), mimeType), metadata);
        }
        if (source instanceof Base64Source base64) {
            String mimeType =
                    block.getMimeType() != null ? block.getMimeType() : base64.getMediaType();
            return new DocumentInputContent(
                    block.getId(),
                    new InputContentDataSource(base64.getData(), mimeType),
                    metadata);
        }
        if (source instanceof FileIdSource fileId) {
            // The protocol's file source carries an opaque provider handle, which is exactly what
            // a FileIdSource is; the peer resolves it against the named provider.
            String mimeType = block.getMimeType();
            if (mimeType == null || mimeType.isBlank()) {
                String inferred = name != null ? MediaUtils.determineMediaType(name) : null;
                if (inferred != null && !"application/octet-stream".equals(inferred)) {
                    mimeType = inferred;
                }
            }
            return new DocumentInputContent(
                    block.getId(),
                    new InputContentFileSource(fileId.getFileId(), fileId.getProvider(), mimeType),
                    metadata);
        }
        return null;
    }

    /**
     * Convert a list of AgentScope messages to AG-UI messages.
     *
     * <p>Each generated AG-UI message receives a unique ID in the format
     * {@code agui::sourceId::uuid}, where {@code uuid} is a random UUID without hyphens. After the
     * prefix, the source ID is everything before the last {@code ::}. An ID that already carries
     * the prefix is reused, so repeated conversions do not append another marker.
     *
     * <p>The output list may contain more messages than the input list because messages that mix
     * reasoning with other content or contain multiple tool results are expanded.
     *
     * @param msgs The AgentScope messages to convert
     * @return The converted AG-UI messages
     */
    public List<AguiMessage> toAguiMessageList(List<Msg> msgs) {
        return msgs.stream()
                .flatMap(msg -> toAguiMessages(msg).stream())
                .collect(Collectors.toList());
    }

    /**
     * Convert an AG-UI message to an AgentScope message.
     *
     * @param aguiMessage The AG-UI message to convert
     * @return The converted AgentScope message
     */
    public Msg toMsg(AguiMessage aguiMessage) {
        MsgRole role = convertRole(aguiMessage.getRole());
        List<ContentBlock> blocks = new ArrayList<>();

        // Handle content: plain text or structured blocks
        MessageContent content = aguiMessage.getContent();
        if (content instanceof MessageContent.Text text) {
            if (aguiMessage.isReasoningMessage()) {
                addThinkingBlock(blocks, text.value());
            } else {
                addTextBlock(blocks, text.value(), aguiMessage);
            }
        } else if (content instanceof MessageContent.Blocks blocksContent) {
            if (!aguiMessage.isUserMessage()
                    && !aguiMessage.isToolMessage()
                    && blocksContent.parts().stream()
                            .allMatch(TextInputContent.class::isInstance)) {
                throw new IllegalArgumentException(
                        "Structured content blocks are only supported for AG-UI user and tool"
                                + " messages");
            }
            List<ContentBlock> contentBlocks = new ArrayList<>();
            for (InputContent input : blocksContent.parts()) {
                contentBlocks.add(toContentBlock(input));
            }
            if (aguiMessage.isToolMessage() && hasToolCallId(aguiMessage)) {
                String error = aguiMessage.getError();
                if (error != null
                        && !error.isBlank()
                        && contentBlocks.stream()
                                .noneMatch(
                                        block ->
                                                block instanceof TextBlock text
                                                        && error.equals(text.getText()))) {
                    contentBlocks.add(0, TextBlock.builder().text(error).build());
                }
                blocks.add(
                        ToolResultBlock.builder()
                                .id(aguiMessage.getToolCallId())
                                .output(contentBlocks)
                                .state(
                                        error != null && !error.isBlank()
                                                ? ToolResultState.ERROR
                                                : resolveToolResultState(aguiMessage))
                                .build());
            } else {
                blocks.addAll(contentBlocks);
            }
        } else if (aguiMessage.isToolMessage() && hasToolCallId(aguiMessage)) {
            // Tool message with no content (e.g. frontend tool returning nothing): still
            // emit a ToolResultBlock so the pending tool call is resolved downstream.
            addTextBlock(blocks, "", aguiMessage);
        }

        // Add tool calls if present (for assistant messages)
        if (aguiMessage.hasToolCalls()) {
            for (AguiToolCall tc : aguiMessage.getToolCalls()) {
                blocks.add(toToolUseBlock(tc));
            }
        }

        Msg.Builder msgBuilder =
                Msg.builder()
                        .id(aguiMessage.getId())
                        .name(aguiMessage.getName())
                        .role(role)
                        .content(blocks);
        if (aguiMessage.isToolMessage()
                && !hasToolCallId(aguiMessage)
                && aguiMessage.getStatus() != null
                && !aguiMessage.getStatus().isBlank()
                && resolveToolResultState(aguiMessage) != ToolResultState.SUCCESS) {
            // Tool messages without a tool call id cannot carry a ToolResultBlock; keep the
            // reported status as metadata instead of silently dropping it.
            msgBuilder.metadata(Map.of("agui.toolResultStatus", aguiMessage.getStatus()));
        }
        return msgBuilder.build();
    }

    /**
     * Convert a list of AG-UI messages to AgentScope messages.
     *
     * @param aguiMessages The AG-UI messages to convert
     * @return The converted AgentScope messages
     */
    public List<Msg> toMsgList(List<AguiMessage> aguiMessages) {
        return aguiMessages.stream().map(this::toMsg).collect(Collectors.toList());
    }

    /**
     * Convert an AG-UI run input to AgentScope messages, including official resume entries.
     *
     * @param input The AG-UI run input
     * @return The converted AgentScope messages
     */
    public List<Msg> toMsgList(RunAgentInput input) {
        return toMsgList(input, Map.of());
    }

    /**
     * Convert an AG-UI run input to AgentScope messages, resolving resume entries through known
     * originating interrupts when available.
     *
     * <p>Some clients (notably CopilotKit {@code useInterrupt.resolve()}) send both a {@code
     * role:"tool"} message and a matching {@code resume[]} entry for the same {@code toolCallId}.
     * Ordinary tool resumes that would duplicate an already-present {@link ToolResultBlock} id are
     * skipped so {@code ReActAgent} does not throw {@code Duplicate tool result ID}. Permission
     * confirm resumes still produce a USER {@link ConfirmResult} message and are never skipped on
     * that basis.
     *
     * @param input The AG-UI run input
     * @param resumeInterrupts Mapping from interrupt ID to the originating interrupt
     * @return The converted AgentScope messages
     */
    public List<Msg> toMsgList(
            RunAgentInput input, Map<String, AguiEvent.Interrupt> resumeInterrupts) {
        Objects.requireNonNull(input, "input cannot be null");
        List<Msg> msgs = new ArrayList<>(toMsgList(input.getMessages()));
        Set<String> existingToolResultIds = collectToolResultIds(msgs);
        Map<String, AguiEvent.Interrupt> interrupts =
                resumeInterrupts != null ? resumeInterrupts : Map.of();
        for (AguiResume resume : input.getResume()) {
            AguiEvent.Interrupt interrupt = interrupts.get(resume.getInterruptId());
            String toolCallId = resolveToolCallId(resume.getInterruptId(), interrupt);
            if (toolCallId == null || toolCallId.isBlank()) {
                continue;
            }
            if (isPermissionConfirmInterrupt(interrupt)) {
                msgs.add(toConfirmResultMsg(resume, toolCallId, interrupt));
            } else if (!existingToolResultIds.contains(toolCallId)) {
                msgs.add(toToolResultMsg(resume, toolCallId));
                existingToolResultIds.add(toolCallId);
            }
        }
        return List.copyOf(msgs);
    }

    /**
     * Convert an AG-UI role string to an AgentScope MsgRole.
     *
     * @param role The AG-UI role string
     * @return The corresponding MsgRole
     */
    private MsgRole convertRole(String role) {
        return switch (role.toLowerCase(Locale.ROOT)) {
            case "user" -> MsgRole.USER;
            case "assistant" -> MsgRole.ASSISTANT;
            case "system" -> MsgRole.SYSTEM;
            case "tool" -> MsgRole.TOOL;
            case "reasoning" -> MsgRole.ASSISTANT;
            default -> MsgRole.USER;
        };
    }

    /**
     * Convert an AgentScope MsgRole to an AG-UI role string.
     *
     * @param role The AgentScope MsgRole
     * @return The corresponding role string
     */
    private String convertRole(MsgRole role) {
        return switch (role) {
            case USER -> "user";
            case ASSISTANT -> "assistant";
            case SYSTEM -> "system";
            case TOOL -> "tool";
        };
    }

    /**
     * Add a text content block for the given text, wrapping in a ToolResultBlock for tool messages.
     *
     * @param blocks the target block list
     * @param text the text content
     * @param aguiMessage the source message (for role/tool-call-id context)
     */
    private void addTextBlock(List<ContentBlock> blocks, String text, AguiMessage aguiMessage) {
        if (aguiMessage.isToolMessage() && hasToolCallId(aguiMessage)) {
            String error = aguiMessage.getError();
            if (error != null && !error.isBlank()) {
                blocks.add(
                        ToolResultBlock.builder()
                                .id(aguiMessage.getToolCallId())
                                .output(
                                        TextBlock.builder()
                                                .text(
                                                        text == null
                                                                        || text.isEmpty()
                                                                        || error.equals(text)
                                                                ? error
                                                                : error + "\n" + text)
                                                .build())
                                .state(ToolResultState.ERROR)
                                .build());
                return;
            }
            // Tool results must always carry a ToolResultBlock, even when the frontend
            // returned empty content.
            String resultText = text != null ? text : "";
            blocks.add(
                    ToolResultBlock.builder()
                            .id(aguiMessage.getToolCallId())
                            .output(TextBlock.builder().text(resultText).build())
                            .state(resolveToolResultState(aguiMessage))
                            .build());
            return;
        }
        if (text == null || text.isEmpty()) {
            return;
        }
        blocks.add(TextBlock.builder().text(text).build());
    }

    private boolean hasToolCallId(AguiMessage aguiMessage) {
        String toolCallId = aguiMessage.getToolCallId();
        return toolCallId != null && !toolCallId.isBlank();
    }

    /**
     * Resolve the optional AG-UI status extension, retaining successful legacy behavior.
     *
     * <p>Unrecognized status values fall back to {@link ToolResultState#ERROR} so an unknown
     * tool-result status is never reported as success.
     */
    private ToolResultState resolveToolResultState(AguiMessage aguiMessage) {
        String status = aguiMessage.getStatus();
        if (status == null || status.isBlank()) {
            return ToolResultState.SUCCESS;
        }
        try {
            return ToolResultState.valueOf(status.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            for (ToolResultState state : ToolResultState.values()) {
                if (state.getValue().equalsIgnoreCase(status.trim())) {
                    return state;
                }
            }
            logger.warn(
                    "Unrecognized AG-UI tool result status '{}'; treating the tool result as"
                            + " ERROR",
                    status);
            return ToolResultState.ERROR;
        }
    }

    private void addThinkingBlock(List<ContentBlock> blocks, String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        blocks.add(ThinkingBlock.builder().thinking(text).build());
    }

    private static void appendContent(StringBuilder target, String value) {
        if (value == null || value.isEmpty()) {
            return;
        }
        if (target.length() > 0) {
            target.append("\n");
        }
        target.append(value);
    }

    private static String mediaReference(String kind, Source source) {
        if (source instanceof URLSource url) {
            String mimeType = url.getMimeType();
            return "["
                    + kind
                    + ": "
                    + url.getUrl()
                    + (mimeType == null || mimeType.isBlank() ? "" : ", " + mimeType)
                    + "]";
        }
        if (source instanceof Base64Source base64) {
            return "[" + kind + ": inline " + base64.getMediaType() + "]";
        }
        if (source instanceof FileIdSource fileId) {
            return "[" + kind + ": " + fileId.getProvider() + "/" + fileId.getFileId() + "]";
        }
        return "[" + kind + ": unsupported source]";
    }

    /**
     * Join the text and document-reference parts of a tool result into a single string.
     */
    private static String toolResultText(ToolResultBlock trb) {
        StringBuilder text = new StringBuilder();
        for (ContentBlock output : trb.getOutput()) {
            if (output instanceof TextBlock tb) {
                appendContent(text, tb.getText());
            } else if (output instanceof DocumentBlock db) {
                appendContent(text, DocumentReferenceRenderer.render(db));
            }
        }
        return text.toString();
    }

    /**
     * Build one AG-UI tool message from a single AgentScope tool result.
     */
    private AguiMessage toolResultMessage(Msg msg, ToolResultBlock result) {
        String id = generatedMessageId(msg);
        boolean error = result.getState() == ToolResultState.ERROR;
        StringBuilder text = new StringBuilder();
        List<InputContent> parts = new ArrayList<>();
        for (ContentBlock output : result.getOutput()) {
            if (output instanceof TextBlock textBlock) {
                appendContent(text, textBlock.getText());
            } else if (output instanceof ImageBlock image) {
                addMediaInputContent(parts, image.getSource(), ImageInputContent::new);
            } else if (output instanceof AudioBlock audio) {
                addMediaInputContent(parts, audio.getSource(), AudioInputContent::new);
            } else if (output instanceof VideoBlock video) {
                addMediaInputContent(parts, video.getSource(), VideoInputContent::new);
            } else if (output instanceof DataBlock data) {
                InputContent inputContent = dataBlockInputContent(data.getSource());
                if (inputContent != null) {
                    parts.add(inputContent);
                }
            } else if (output instanceof DocumentBlock document) {
                InputContent documentContent = toDocumentInputContent(document);
                if (documentContent != null) {
                    parts.add(documentContent);
                } else {
                    appendContent(text, DocumentReferenceRenderer.render(document));
                }
            }
        }
        if (error && text.toString().isBlank()) {
            String fallback = toolResultText(result);
            text.setLength(0);
            text.append(fallback.isBlank() ? "Tool execution failed" : fallback);
        }
        MessageContent content;
        if (parts.isEmpty()) {
            content = new MessageContent.Text(text.toString());
        } else {
            if (!text.isEmpty()) {
                parts.add(new TextInputContent(text.toString()));
            }
            content = new MessageContent.Blocks(parts);
        }
        return new AguiMessage(
                id,
                convertRole(msg.getRole()),
                msg.getName(),
                content,
                null,
                result.getId(),
                error ? text.toString() : null);
    }

    private static String generatedMessageId(Msg msg) {
        String id = msg.getId();
        return id.startsWith("agui::")
                ? id
                : "agui::" + id + "::" + UUID.randomUUID().toString().replace("-", "");
    }

    /**
     * Convert an AG-UI {@link InputContent} to an AgentScope {@link ContentBlock}.
     *
     * <p>Uses instanceof pattern matching over the sealed {@link InputContent} hierarchy.
     * When a new InputContent subtype is added, the final {@code throw} provides a
     * runtime safety net. On Java 21+, this can be upgraded to exhaustive switch
     * pattern matching for compile-time enforcement.
     *
     * @param input the AG-UI input content part
     * @return the converted content block
     */
    private ContentBlock toContentBlock(InputContent input) {
        if (input instanceof TextInputContent text) {
            return TextBlock.builder().text(text.text()).build();
        }
        if (input instanceof ImageInputContent image) {
            return ImageBlock.builder().source(toSource(image.source())).build();
        }
        if (input instanceof AudioInputContent audio) {
            return AudioBlock.builder().source(toSource(audio.source())).build();
        }
        if (input instanceof VideoInputContent video) {
            return VideoBlock.builder().source(toSource(video.source())).build();
        }
        if (input instanceof DocumentInputContent document) {
            return DocumentBlock.builder()
                    .id(document.id())
                    .source(toSource(document.source()))
                    .mimeType(mimeTypeOf(document.source()))
                    .metadata(document.metadata())
                    .build();
        }
        throw new IllegalStateException(
                "Unhandled InputContent type: "
                        + (input == null ? "null" : input.getClass().getSimpleName()));
    }

    /**
     * Reads the MIME type an AG-UI content source declares, if any.
     *
     * @param inputSource the AG-UI protocol source
     * @return declared MIME type, or {@code null}
     */
    private static String mimeTypeOf(InputContentSource inputSource) {
        if (inputSource instanceof InputContentUrlSource url) {
            return url.mimeType();
        }
        if (inputSource instanceof InputContentDataSource data) {
            return data.mimeType();
        }
        if (inputSource instanceof InputContentFileSource file) {
            return file.mimeType();
        }
        return null;
    }

    /**
     * Convert an AG-UI protocol {@link InputContentSource} to an AgentScope {@link Source}.
     *
     * <p>Mapping:
     * <ul>
     *   <li>{@link InputContentUrlSource} (type:"url", value) &rarr; {@link URLSource} (url)</li>
     *   <li>{@link InputContentDataSource} (type:"data", value) &rarr; {@link Base64Source} (data)</li>
     *   <li>{@link InputContentFileSource} (type:"file", value, provider) &rarr; {@link FileIdSource}
     *       (fileId, provider); a handle without a provider keeps the round trip with the neutral
     *       {@code agui} provider name, since {@link FileIdSource} requires one</li>
     * </ul>
     *
     * @param inputSource the AG-UI protocol source
     * @return the AgentScope internal source
     */
    private Source toSource(InputContentSource inputSource) {
        if (inputSource instanceof InputContentUrlSource url) {
            return new URLSource(url.value(), url.mimeType());
        }
        if (inputSource instanceof InputContentDataSource data) {
            return new Base64Source(data.mimeType(), data.value());
        }
        if (inputSource instanceof InputContentFileSource file) {
            return new FileIdSource(
                    file.provider() != null ? file.provider() : AGUI_FILE_PROVIDER, file.value());
        }
        throw new IllegalStateException("Unhandled InputContentSource type: " + inputSource);
    }

    /**
     * Appends an AG-UI input content for a media block source, when the source can be expressed.
     *
     * @param target the target input content list
     * @param source the AgentScope media source
     * @param factory builds the typed AG-UI input content for the block kind
     */
    private static void addMediaInputContent(
            List<InputContent> target,
            Source source,
            BiFunction<InputContentSource, Map<String, Object>, InputContent> factory) {
        InputContentSource inputSource = toInputContentSource(source);
        if (inputSource != null) {
            target.add(factory.apply(inputSource, Collections.emptyMap()));
        }
    }

    /**
     * Maps an AgentScope media {@link Source} onto the AG-UI protocol source model.
     *
     * <p>Mapping:
     * <ul>
     *   <li>{@link URLSource} &rarr; {@link InputContentUrlSource} (type {@code url})</li>
     *   <li>{@link Base64Source} &rarr; {@link InputContentDataSource} (type {@code data})</li>
     *   <li>{@link FileIdSource} &rarr; {@link InputContentFileSource} (type {@code file}),
     *       preserving the provider that issued the handle</li>
     * </ul>
     *
     * @param source the AgentScope media source
     * @return the AG-UI protocol source, or {@code null} when the source cannot be expressed
     */
    private static InputContentSource toInputContentSource(Source source) {
        if (source instanceof URLSource url) {
            return new InputContentUrlSource(url.getUrl(), url.getMimeType());
        }
        if (source instanceof Base64Source base64) {
            return new InputContentDataSource(base64.getData(), base64.getMediaType());
        }
        if (source instanceof FileIdSource fileId) {
            return new InputContentFileSource(fileId.getFileId(), fileId.getProvider(), null);
        }
        return null;
    }

    /**
     * Builds the AG-UI input content for a {@link DataBlock}, routing by MIME type.
     *
     * <p>URL sources keep resolving the MIME type from the URL; inline data uses its declared
     * media type; a provider file handle, whose bytes are not inspectable here, maps to the
     * document part as the protocol's generic carrier for opaque data.
     *
     * @param source the data block source
     * @return the AG-UI input content, or {@code null} when the MIME type cannot be resolved
     */
    private static InputContent dataBlockInputContent(Source source) {
        if (source instanceof Base64Source base64) {
            String mediaType = base64.getMediaType();
            return typedDataBlockInputContent(
                    new InputContentDataSource(base64.getData(), mediaType), mediaType);
        }
        if (source instanceof FileIdSource fileId) {
            return new DocumentInputContent(
                    new InputContentFileSource(fileId.getFileId(), fileId.getProvider(), null),
                    Collections.emptyMap());
        }
        if (!(source instanceof URLSource url)) {
            return null;
        }
        String mimeType;
        try {
            mimeType = MediaUtils.resolveMimeType(url);
        } catch (IllegalArgumentException unreadableMimeType) {
            return null;
        }
        return typedDataBlockInputContent(
                new InputContentUrlSource(url.getUrl(), mimeType), mimeType);
    }

    private static InputContent typedDataBlockInputContent(
            InputContentSource inputSource, String mimeType) {
        if (mimeType.startsWith("image/")) {
            return new ImageInputContent(inputSource, Collections.emptyMap());
        }
        if (mimeType.startsWith("audio/")) {
            return new AudioInputContent(inputSource, Collections.emptyMap());
        }
        if (mimeType.startsWith("video/")) {
            return new VideoInputContent(inputSource, Collections.emptyMap());
        }
        return new DocumentInputContent(inputSource, Collections.emptyMap());
    }

    /**
     * Convert an AG-UI tool call to an AgentScope ToolUseBlock.
     *
     * @param tc The AG-UI tool call
     * @return The converted ToolUseBlock
     */
    private ToolUseBlock toToolUseBlock(AguiToolCall tc) {
        Map<String, Object> input = parseJsonArguments(tc.getFunction().getArguments());
        return ToolUseBlock.builder()
                .id(tc.getId())
                .name(tc.getFunction().getName())
                .input(input)
                .build();
    }

    /**
     * Convert an AgentScope ToolUseBlock to an AG-UI tool call.
     *
     * @param tub The AgentScope ToolUseBlock
     * @return The converted AG-UI tool call
     */
    private AguiToolCall toAguiToolCall(ToolUseBlock tub) {
        String arguments = serializeArguments(tub.getInput());
        AguiFunctionCall function = new AguiFunctionCall(tub.getName(), arguments);
        return new AguiToolCall(tub.getId(), function);
    }

    /**
     * Parse JSON arguments string to a Map.
     *
     * @param arguments The JSON arguments string
     * @return The parsed Map
     */
    private Map<String, Object> parseJsonArguments(String arguments) {
        if (arguments == null || arguments.isEmpty()) {
            return Map.of();
        }
        try {
            return JsonUtils.getJsonCodec()
                    .fromJson(arguments, new TypeReference<Map<String, Object>>() {});
        } catch (JsonException e) {
            return Map.of();
        }
    }

    private static Set<String> collectToolResultIds(List<Msg> msgs) {
        Set<String> ids = new HashSet<>();
        for (Msg msg : msgs) {
            if (msg.getContent() == null) {
                continue;
            }
            for (ContentBlock block : msg.getContent()) {
                if (block instanceof ToolResultBlock toolResult
                        && toolResult.getId() != null
                        && !toolResult.getId().isBlank()) {
                    ids.add(toolResult.getId());
                }
            }
        }
        return ids;
    }

    private Msg toToolResultMsg(AguiResume resume, String toolCallId) {
        ToolResultState state =
                resume.isCancelled() ? ToolResultState.INTERRUPTED : ToolResultState.SUCCESS;
        ToolResultBlock result =
                ToolResultBlock.builder()
                        .id(toolCallId)
                        .output(TextBlock.builder().text(resumeContent(resume)).build())
                        .metadata(
                                Map.of(
                                        "agui.interruptId", resume.getInterruptId(),
                                        "agui.resumeStatus", resume.getStatus()))
                        .state(state)
                        .build();
        return Msg.builder()
                .id("agui-resume-" + resume.getInterruptId())
                .role(MsgRole.TOOL)
                .content(result)
                .build();
    }

    /**
     * Build a {@link Msg} carrying a {@link ConfirmResult} for a permission-mode tool confirmation
     * resume.
     *
     * <p>The resulting Msg is a USER-role message whose metadata contains a single-entry {@code
     * List<ConfirmResult>} under {@link Msg#METADATA_CONFIRM_RESULTS}. The {@code ToolUseBlock}
     * inside the {@link ConfirmResult} is reconstructed from the originating interrupt metadata so
     * that its {@code content} field (the tool arguments as a JSON-object string) is guaranteed
     * non-null, avoiding the {@code "argument content is null"} bug in
     * {@code ReActAgent.applyConfirmResults}.
     *
     * @param resume the AG-UI resume entry
     * @param toolCallId the resolved tool call ID
     * @param interrupt the originating interrupt containing tool metadata
     * @return a USER-role Msg with the confirmation result
     */
    private Msg toConfirmResultMsg(
            AguiResume resume, String toolCallId, AguiEvent.Interrupt interrupt) {
        boolean approved = isApproved(resume);
        Map<String, Object> metadata = interrupt.metadata();

        String toolName = metadata != null ? stringValue(metadata.get(METADATA_TOOL_NAME)) : null;
        Map<String, Object> toolInput = null;
        String toolContent = null;
        if (metadata != null) {
            Object inputObj = metadata.get(METADATA_TOOL_INPUT);
            if (inputObj instanceof Map) {
                toolInput = toStringObjectMap(inputObj, METADATA_TOOL_INPUT);
            }
            toolContent = stringValue(metadata.get(METADATA_TOOL_CONTENT));
        }
        Map<String, Object> editedArgs = editedArgs(resume);
        if (editedArgs != null) {
            toolInput = editedArgs;
            toolContent = serializeArguments(editedArgs);
        }

        ToolUseBlock toolUseBlock =
                ToolUseBlock.builder()
                        .id(toolCallId)
                        .name(toolName)
                        .input(toolInput)
                        .content(toolContent)
                        .build();

        ConfirmResult confirmResult =
                new ConfirmResult(approved, toolUseBlock, null, reason(resume));
        return Msg.builder()
                .id("agui-confirm-" + resume.getInterruptId())
                .role(MsgRole.USER)
                .textContent(approved ? "approved" : "denied")
                .metadata(Map.of(Msg.METADATA_CONFIRM_RESULTS, List.of(confirmResult)))
                .build();
    }

    /**
     * Determine whether the user approved the tool.
     *
     * <p>If the status is {@code cancelled}, the tool is denied. Otherwise, only an explicit
     * {@code approved: true} boolean field approves the tool.
     */
    private static boolean isApproved(AguiResume resume) {
        if (resume.isCancelled()) {
            return false;
        }
        Object payload = resume.getPayload();
        if (payload instanceof Map<?, ?> map) {
            return Boolean.TRUE.equals(map.get(RESUME_PAYLOAD_APPROVED));
        }
        return false;
    }

    private static Map<String, Object> editedArgs(AguiResume resume) {
        Object payload = resume.getPayload();
        if (!(payload instanceof Map<?, ?> map) || !map.containsKey(RESUME_PAYLOAD_EDITED_ARGS)) {
            return null;
        }
        return toStringObjectMap(map.get(RESUME_PAYLOAD_EDITED_ARGS), RESUME_PAYLOAD_EDITED_ARGS);
    }

    private static Map<String, Object> toStringObjectMap(Object value, String fieldName) {
        if (!(value instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException(fieldName + " must be a JSON object when present");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                throw new IllegalArgumentException(
                        fieldName + " must contain only string property names");
            }
            result.put(key, entry.getValue());
        }
        return Collections.unmodifiableMap(result);
    }

    private static String reason(AguiResume resume) {
        Object payload = resume.getPayload();
        if (!(payload instanceof Map<?, ?> map)) {
            return null;
        }
        String reason = stringValue(map.get(RESUME_PAYLOAD_REASON));
        return reason == null || reason.isBlank() ? null : reason;
    }

    private static String stringValue(Object value) {
        return value instanceof String s ? s : null;
    }

    private static boolean isPermissionConfirmInterrupt(AguiEvent.Interrupt interrupt) {
        if (interrupt == null || !TOOL_CALL_INTERRUPT_REASON.equals(interrupt.reason())) {
            return false;
        }
        Map<String, Object> metadata = interrupt.metadata();
        return metadata != null
                && INTERRUPT_KIND_PERMISSION_CONFIRM.equals(
                        metadata.get(METADATA_AGENTSCOPE_INTERRUPT_KIND));
    }

    private String resumeContent(AguiResume resume) {
        if (resume.isCancelled()) {
            return "Interrupt cancelled by user";
        }
        Object payload = resume.getPayload();
        if (payload == null) {
            return "";
        }
        if (payload instanceof String text) {
            return text;
        }
        try {
            return JsonUtils.getJsonCodec().toJson(payload);
        } catch (JsonException e) {
            return String.valueOf(payload);
        }
    }

    private String resolveToolCallId(String interruptId, AguiEvent.Interrupt interrupt) {
        if (interrupt != null
                && interrupt.toolCallId() != null
                && !interrupt.toolCallId().isBlank()) {
            return interrupt.toolCallId();
        }
        if (interrupt != null && !TOOL_CALL_INTERRUPT_REASON.equals(interrupt.reason())) {
            return null;
        }
        if (interruptId == null || interruptId.isBlank()) {
            return null;
        }
        int separator = interruptId.lastIndexOf(':');
        if (separator >= 0 && separator < interruptId.length() - 1) {
            return interruptId.substring(separator + 1);
        }
        return interruptId;
    }

    /**
     * Serialize arguments Map to JSON string.
     *
     * @param arguments The arguments Map
     * @return The JSON string
     */
    private String serializeArguments(Map<String, Object> arguments) {
        if (arguments == null || arguments.isEmpty()) {
            return "{}";
        }
        try {
            return JsonUtils.getJsonCodec().toJson(arguments);
        } catch (JsonException e) {
            return "{}";
        }
    }
}
