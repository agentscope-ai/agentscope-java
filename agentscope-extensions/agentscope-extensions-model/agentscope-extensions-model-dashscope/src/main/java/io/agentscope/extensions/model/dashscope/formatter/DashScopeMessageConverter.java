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

import io.agentscope.core.formatter.DocumentReferenceRenderer;
import io.agentscope.core.message.AudioBlock;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.HintBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.message.VideoBlock;
import io.agentscope.extensions.model.dashscope.dto.DashScopeContentPart;
import io.agentscope.extensions.model.dashscope.dto.DashScopeMessage;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Converts AgentScope Msg objects to DashScope DTO message types.
 *
 * <p>This class provides unified conversion methods for both simple text messages
 * and multimodal messages containing images, videos, and audio.
 */
public class DashScopeMessageConverter {

    private static final Logger log = LoggerFactory.getLogger(DashScopeMessageConverter.class);

    private final DashScopeMediaConverter mediaConverter;
    private final DashScopeToolsHelper toolsHelper;
    private final Function<List<ContentBlock>, String> toolResultConverter;
    private final boolean preserveThinking;

    public DashScopeMessageConverter(Function<List<ContentBlock>, String> toolResultConverter) {
        this(toolResultConverter, false);
    }

    /**
     * Creates a converter with optional thinking replay.
     *
     * @param toolResultConverter converts tool result output blocks to text
     * @param preserveThinking when true, assistant ThinkingBlocks are replayed as
     *     {@code reasoning_content}; only enable for models officially documented to accept
     *     thinking history (DashScope {@code preserve_thinking})
     */
    public DashScopeMessageConverter(
            Function<List<ContentBlock>, String> toolResultConverter, boolean preserveThinking) {
        this.mediaConverter = new DashScopeMediaConverter();
        this.toolsHelper = new DashScopeToolsHelper();
        this.toolResultConverter = toolResultConverter;
        this.preserveThinking = preserveThinking;
    }

    boolean isPreserveThinking() {
        return preserveThinking;
    }

    /**
     * Convert single Msg to DashScopeMessage.
     *
     * <p>This is the main entry point for message conversion. It automatically selects
     * the appropriate format based on the message content and the hasMediaContent flag.
     *
     * @param msg The message to convert
     * @param useMultimodalFormat Whether to use multimodal content format (List of content parts)
     * @return The converted DashScopeMessage
     */
    public DashScopeMessage convertToMessage(Msg msg, boolean useMultimodalFormat) {
        return convertToMessage(msg, useMultimodalFormat, false);
    }

    DashScopeMessage convertToMessage(
            Msg msg, boolean useMultimodalFormat, boolean replayEncryptedContent) {
        DashScopeMessage result;
        if (useMultimodalFormat) {
            result = convertToMultimodalContent(msg);
        } else {
            result = convertToSimpleContent(msg);
        }

        // Apply cache_control from message metadata if manually marked
        applyCacheControlFromMetadata(msg, result);

        if (preserveThinking && msg.getRole() == MsgRole.ASSISTANT) {
            replayReasoningContent(msg, result, replayEncryptedContent);
        }

        return result;
    }

    private void replayReasoningContent(
            Msg msg, DashScopeMessage result, boolean replayEncryptedContent) {
        String reasoning =
                msg.getContentBlocks(ThinkingBlock.class).stream()
                        .map(ThinkingBlock::getThinking)
                        .filter(text -> text != null && !text.isEmpty())
                        .collect(Collectors.joining());
        if (!reasoning.isEmpty()) {
            result.setReasoningContent(reasoning);
        }
        if (replayEncryptedContent) {
            String encryptedContent = extractEncryptedContent(msg);
            if (encryptedContent != null) {
                result.setEncryptedContent(encryptedContent);
            }
        }
    }

    private String extractEncryptedContent(Msg msg) {
        String lastValid = null;
        for (ThinkingBlock block : msg.getContentBlocks(ThinkingBlock.class)) {
            Map<String, Object> metadata = block.getMetadata();
            if (metadata == null) {
                continue;
            }
            Object value = metadata.get(DashScopeMessage.ENCRYPTED_CONTENT_METADATA_KEY);
            if (value instanceof String encrypted && !encrypted.isEmpty()) {
                lastValid = encrypted;
            }
        }
        return lastValid;
    }

    /**
     * Convert message to multimodal format with List of content parts.
     *
     * <p>This unified method handles all message roles including TOOL, ASSISTANT, USER, and SYSTEM.
     * It properly handles all content block types: TextBlock, ImageBlock, VideoBlock, AudioBlock,
     * ThinkingBlock (skipped), and ToolResultBlock.
     *
     * @param msg The message to convert
     * @return DashScopeMessage with multimodal content format
     */
    private DashScopeMessage convertToMultimodalContent(Msg msg) {
        // Special handling for TOOL role messages
        if (msg.getRole() == MsgRole.TOOL) {
            return convertToolRoleMessage(msg);
        }

        List<DashScopeContentPart> contents = new ArrayList<>();

        for (ContentBlock block : msg.getContent()) {
            if (block instanceof TextBlock tb) {
                contents.add(DashScopeContentPart.text(tb.getText()));
            } else if (block instanceof ImageBlock imageBlock) {
                try {
                    contents.add(mediaConverter.convertImageBlockToContentPart(imageBlock));
                } catch (Exception e) {
                    log.warn("Failed to process ImageBlock: {}", e.getMessage());
                    contents.add(
                            DashScopeContentPart.text(
                                    "[Image - processing failed: " + e.getMessage() + "]"));
                }
            } else if (block instanceof VideoBlock videoBlock) {
                try {
                    contents.add(mediaConverter.convertVideoBlockToContentPart(videoBlock));
                } catch (Exception e) {
                    log.warn("Failed to process VideoBlock: {}", e.getMessage());
                    contents.add(
                            DashScopeContentPart.text(
                                    "[Video - processing failed: " + e.getMessage() + "]"));
                }
            } else if (block instanceof AudioBlock audioBlock) {
                try {
                    contents.add(mediaConverter.convertAudioBlockToContentPart(audioBlock));
                } catch (Exception e) {
                    log.warn("Failed to process AudioBlock: {}", e.getMessage());
                    contents.add(
                            DashScopeContentPart.text(
                                    "[Audio - processing failed: " + e.getMessage() + "]"));
                }
            } else if (block instanceof DataBlock dataBlock) {
                try {
                    contents.add(mediaConverter.convertDataBlockToContentPart(dataBlock));
                } catch (Exception e) {
                    log.warn("Failed to process DataBlock: {}", e.getMessage());
                    contents.add(
                            DashScopeContentPart.text(
                                    "[Media - processing failed: " + e.getMessage() + "]"));
                }
            } else if (block instanceof DocumentBlock documentBlock) {
                // qwen-doc-turbo reads public URLs from a doc_url part inside the user turn
                // itself. File-id documents ride on the injected fileid:// system message, so the
                // reference here keeps the turn self-describing.
                if (msg.getRole() == MsgRole.USER
                        && documentBlock.getSource() instanceof URLSource) {
                    contents.add(
                            DashScopeContentPart.docUrl(
                                    List.of(DashScopeChatFormatter.documentUrl(documentBlock)),
                                    DashScopeChatFormatter.fileParsingStrategy(documentBlock)));
                } else if (msg.getRole() == MsgRole.USER) {
                    contents.add(
                            DashScopeContentPart.text(
                                    DashScopeChatFormatter.documentReference(documentBlock)));
                } else {
                    // returnDirect tool deliveries put documents on assistant turns; the
                    // history keeps a reference there instead of losing the attachment.
                    log.debug(
                            "Rendering a text reference for a DocumentBlock outside a user"
                                    + " message for DashScope: {}",
                            documentBlock.getId());
                    contents.add(
                            DashScopeContentPart.text(
                                    DocumentReferenceRenderer.render(documentBlock)));
                }
            } else if (block instanceof HintBlock hb) {
                contents.add(DashScopeContentPart.text(hb.getHint()));
            } else if (block instanceof ThinkingBlock) {
                log.debug("Skipping ThinkingBlock when formatting for DashScope");
            } else if (block instanceof ToolResultBlock toolResult) {
                String toolResultText = toolResultConverter.apply(toolResult.getOutput());
                if (!toolResultText.isEmpty()) {
                    contents.add(DashScopeContentPart.text(toolResultText));
                }
            }
        }

        // Ensure non-empty content (required by some VL APIs)
        if (contents.isEmpty()) {
            contents.add(DashScopeContentPart.text(""));
        }

        // Document-capable models validate a type discriminator on every content part of the
        // turn; an untyped text part next to a doc_url part is rejected with "User content type
        // must be one of [doc_url,text]". Only document turns are touched so other models keep
        // their exact request shape.
        boolean hasDocumentParts = contents.stream().anyMatch(part -> part.getDocUrl() != null);
        if (hasDocumentParts) {
            for (DashScopeContentPart part : contents) {
                if (part.getDocUrl() == null && part.getText() != null && part.getType() == null) {
                    part.setType(DashScopeContentPart.TYPE_TEXT);
                }
            }
        }

        DashScopeMessage.Builder builder =
                DashScopeMessage.builder()
                        .role(msg.getRole().name().toLowerCase())
                        .content(contents);

        // Handle ASSISTANT tool calls
        if (msg.getRole() == MsgRole.ASSISTANT) {
            List<ToolUseBlock> toolBlocks = msg.getContentBlocks(ToolUseBlock.class);
            if (!toolBlocks.isEmpty()) {
                builder.toolCalls(toolsHelper.convertToolCalls(toolBlocks));
            }
        }

        return builder.build();
    }

    /**
     * Convert TOOL role message to DashScopeMessage.
     *
     * <p>TOOL role messages require special handling with toolCallId and name fields.
     *
     * @param msg The TOOL role message
     * @return DashScopeMessage with tool response format
     */
    private DashScopeMessage convertToolRoleMessage(Msg msg) {
        ToolResultBlock toolResult = msg.getFirstContentBlock(ToolResultBlock.class);
        if (toolResult != null) {
            List<DashScopeContentPart> content =
                    hasMediaContent(toolResult.getOutput())
                            ? convertContentBlocks(toolResult.getOutput())
                            : List.of(
                                    DashScopeContentPart.text(
                                            toolResultConverter.apply(toolResult.getOutput())));

            return DashScopeMessage.builder()
                    .role("tool")
                    .toolCallId(toolResult.getId())
                    .name(toolResult.getName())
                    .content(content)
                    .build();
        }

        // Fallback: no ToolResultBlock found, use text content
        return DashScopeMessage.builder()
                .role("tool")
                .content(List.of(DashScopeContentPart.text(extractTextContent(msg))))
                .build();
    }

    /**
     * Convert message to simple text format.
     *
     * <p>This method is used when multimodal content is not needed. It handles
     * TOOL role messages and ASSISTANT tool calls appropriately.
     *
     * @param msg The message to convert
     * @return DashScopeMessage with simple text content
     */
    private DashScopeMessage convertToSimpleContent(Msg msg) {
        // Check if message contains tool result - if so, treat as TOOL role
        ToolResultBlock toolResult = msg.getFirstContentBlock(ToolResultBlock.class);
        if (toolResult != null
                && (msg.getRole() == MsgRole.TOOL || msg.getRole() == MsgRole.SYSTEM)) {
            return DashScopeMessage.builder()
                    .role("tool")
                    .toolCallId(toolResult.getId())
                    .name(toolResult.getName())
                    .content(toolResultConverter.apply(toolResult.getOutput()))
                    .build();
        }

        DashScopeMessage.Builder builder =
                DashScopeMessage.builder().role(msg.getRole().name().toLowerCase());

        if (msg.getRole() == MsgRole.ASSISTANT) {
            List<ToolUseBlock> toolBlocks = msg.getContentBlocks(ToolUseBlock.class);
            if (!toolBlocks.isEmpty()) {
                // Assistant with tool calls
                builder.toolCalls(toolsHelper.convertToolCalls(toolBlocks));
                String textContent = extractTextContent(msg);
                // Qwen3 and similar models in thinking mode may produce assistant
                // messages with reasoning_content + tool_calls but null content.
                // DashScope API requires the content field to be present.
                builder.content(textContent.isEmpty() ? "" : textContent);
            } else {
                builder.content(extractTextContent(msg));
            }
        } else {
            builder.content(extractTextContent(msg));
        }

        return builder.build();
    }

    /**
     * Extract text, hints, tool-result text, and document references from a message.
     *
     * @param msg The message to extract text from
     * @return Concatenated text content
     */
    String extractTextContent(Msg msg) {
        String text =
                msg.getContent().stream()
                        .flatMap(
                                block -> {
                                    if (block instanceof TextBlock tb) {
                                        return Stream.of(tb.getText());
                                    } else if (block instanceof HintBlock hb) {
                                        return Stream.of(hb.getHint());
                                    } else if (block instanceof ToolResultBlock result) {
                                        return result.getOutput().stream()
                                                .filter(output -> output instanceof TextBlock)
                                                .map(output -> ((TextBlock) output).getText());
                                    }
                                    return Stream.empty();
                                })
                        .collect(Collectors.joining("\n"));
        // Documents become references on every role: returnDirect tool deliveries put them on
        // assistant turns, and dropping them there would erase the attachment from the history.
        // On a user turn the file itself travels through the doc_url part or the fileid://
        // system message, so naming it here is enough.
        String references =
                msg.getContentBlocks(DocumentBlock.class).stream()
                        .map(DocumentReferenceRenderer::render)
                        .collect(Collectors.joining("\n"));
        if (references.isEmpty()) {
            return text;
        }
        if (text.isEmpty()) {
            return references;
        }
        return text + "\n" + references;
    }

    /**
     * Apply cache_control from Msg metadata to the converted DashScopeMessage.
     *
     * @param msg the source message with metadata
     * @param result the converted DashScope message
     */
    void applyCacheControlFromMetadata(Msg msg, DashScopeMessage result) {
        if (Boolean.TRUE.equals(DashScopeChatFormatter.cacheControlDirective(msg))) {
            DashScopeChatFormatter.setCacheControlOnContent(result);
        }
    }

    /**
     * Check if blocks contain media content (image, audio, video).
     *
     * @param blocks the list of content blocks to check
     * @return true if any block is ImageBlock, AudioBlock, or VideoBlock
     */
    private boolean hasMediaContent(List<ContentBlock> blocks) {
        if (blocks == null) {
            return false;
        }
        for (ContentBlock block : blocks) {
            if (block instanceof ImageBlock
                    || block instanceof AudioBlock
                    || block instanceof VideoBlock
                    || block instanceof DataBlock) {
                return true;
            }
        }
        return false;
    }

    /**
     * Convert content blocks to DashScope content parts for multimodal messages.
     *
     * @param blocks the list of content blocks to convert
     * @return the converted list of DashScopeContentPart
     */
    private List<DashScopeContentPart> convertContentBlocks(List<ContentBlock> blocks) {
        List<DashScopeContentPart> content = new ArrayList<>();
        for (ContentBlock block : blocks) {
            if (block instanceof TextBlock tb) {
                content.add(DashScopeContentPart.text(tb.getText()));
            } else if (block instanceof ImageBlock ib) {
                try {
                    content.add(mediaConverter.convertImageBlockToContentPart(ib));
                } catch (Exception e) {
                    log.warn("Failed to process ImageBlock in tool result: {}", e.getMessage());
                    content.add(
                            DashScopeContentPart.text(
                                    "[Image - processing failed: " + e.getMessage() + "]"));
                }
            } else if (block instanceof AudioBlock ab) {
                try {
                    content.add(mediaConverter.convertAudioBlockToContentPart(ab));
                } catch (Exception e) {
                    log.warn("Failed to process AudioBlock in tool result: {}", e.getMessage());
                    content.add(
                            DashScopeContentPart.text(
                                    "[Audio - processing failed: " + e.getMessage() + "]"));
                }
            } else if (block instanceof VideoBlock vb) {
                try {
                    content.add(mediaConverter.convertVideoBlockToContentPart(vb));
                } catch (Exception e) {
                    log.warn("Failed to process VideoBlock in tool result: {}", e.getMessage());
                    content.add(
                            DashScopeContentPart.text(
                                    "[Video - processing failed: " + e.getMessage() + "]"));
                }
            } else if (block instanceof DataBlock db) {
                try {
                    content.add(mediaConverter.convertDataBlockToContentPart(db));
                } catch (Exception e) {
                    log.warn("Failed to process DataBlock in tool result: {}", e.getMessage());
                    content.add(
                            DashScopeContentPart.text(
                                    "[Media - processing failed: " + e.getMessage() + "]"));
                }
            } else if (block instanceof DocumentBlock documentBlock) {
                content.add(
                        DashScopeContentPart.text(
                                DashScopeChatFormatter.documentReference(documentBlock)));
            }
        }
        return content;
    }
}
