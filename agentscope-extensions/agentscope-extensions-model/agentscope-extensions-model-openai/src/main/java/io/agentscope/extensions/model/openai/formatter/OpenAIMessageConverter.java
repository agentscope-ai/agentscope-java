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

import io.agentscope.core.formatter.DocumentReferenceRenderer;
import io.agentscope.core.formatter.MediaUtils;
import io.agentscope.core.message.AudioBlock;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.HintBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.Source;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.message.VideoBlock;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.model.openai.dto.OpenAIContentPart;
import io.agentscope.extensions.model.openai.dto.OpenAIFunction;
import io.agentscope.extensions.model.openai.dto.OpenAIMessage;
import io.agentscope.extensions.model.openai.dto.OpenAIReasoningDetail;
import io.agentscope.extensions.model.openai.dto.OpenAIToolCall;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Converts AgentScope Msg objects to OpenAI DTO types (for HTTP API).
 *
 * <p>This class handles all message role conversions including system, user, assistant, and tool
 * messages. It supports multimodal content (text, images, audio) and tool calling functionality.
 */
public class OpenAIMessageConverter {

    private static final Logger log = LoggerFactory.getLogger(OpenAIMessageConverter.class);

    private final Function<Msg, String> textExtractor;
    private final Function<List<ContentBlock>, String> toolResultConverter;

    /**
     * Create an OpenAIMessageConverter with required dependency functions.
     *
     * @param textExtractor Function to extract text content from Msg
     * @param toolResultConverter Function to convert tool result blocks to strings
     */
    public OpenAIMessageConverter(
            Function<Msg, String> textExtractor,
            Function<List<ContentBlock>, String> toolResultConverter) {
        this.textExtractor = textExtractor;
        this.toolResultConverter = toolResultConverter;
    }

    /**
     * Convert single Msg to OpenAI DTO Message.
     *
     * @param msg The message to convert
     * @param hasMediaContent Whether the message contains media (images/audio)
     * @return OpenAIMessage for OpenAI API
     * @throws IllegalArgumentException if the input contains multiple tool results. Use
     *     {@link OpenAIChatFormatter#format(List)} to emit one message per result.
     */
    public OpenAIMessage convertToMessage(Msg msg, boolean hasMediaContent) {
        Set<Integer> breakpointBlocks = OpenAIBaseFormatter.resolveBreakpointBlocks(msg);
        // Check if SYSTEM message contains tool result - treat as TOOL role
        OpenAIMessage result;
        if (msg.getRole() == MsgRole.SYSTEM && msg.hasContentBlocks(ToolResultBlock.class)) {
            result = convertToolMessage(msg, breakpointBlocks);
        } else {
            result =
                    switch (msg.getRole()) {
                        case SYSTEM -> convertSystemMessage(msg, breakpointBlocks);
                        case USER -> convertUserMessage(msg, hasMediaContent, breakpointBlocks);
                        case ASSISTANT -> convertAssistantMessage(msg, breakpointBlocks);
                        case TOOL -> convertToolMessage(msg, breakpointBlocks);
                    };
        }

        // Apply cache_control from message metadata if manually marked
        applyCacheControlFromMetadata(msg, result);

        return result;
    }

    /**
     * Convert system message.
     *
     * @param msg The system message
     * @return OpenAIMessage
     */
    private OpenAIMessage convertSystemMessage(Msg msg, Set<Integer> breakpointBlocks) {
        OpenAIMessage.Builder builder = OpenAIMessage.builder().role("system");
        if (msg.getName() != null) {
            builder.name(sanitizeName(msg.getName()));
        }
        if (breakpointBlocks.isEmpty()) {
            String content = textExtractor.apply(msg);
            builder.content(content != null ? content : "");
            return builder.build();
        }
        List<ContentBlock> blocks = msg.getContent();
        List<OpenAIContentPart> parts = new ArrayList<>();
        if (blocks != null) {
            for (int i = 0; i < blocks.size(); i++) {
                ContentBlock block = blocks.get(i);
                OpenAIContentPart part = null;
                if (block instanceof TextBlock tb) {
                    part = OpenAIContentPart.text(tb.getText());
                } else if (block instanceof HintBlock hb) {
                    part = OpenAIContentPart.text(hb.getHint());
                }
                if (part != null) {
                    if (breakpointBlocks.contains(i)) {
                        part.setPromptCacheBreakpoint(
                                OpenAIBaseFormatter.EXPLICIT_CACHE_BREAKPOINT);
                    }
                    parts.add(part);
                }
            }
        }
        if (!parts.isEmpty()) {
            builder.content(parts);
        } else {
            builder.content("");
        }
        return builder.build();
    }

    /**
     * Convert user message with support for multimodal content.
     *
     * @param msg The user message
     * @param hasMediaContent Whether the message contains media
     * @return OpenAIMessage
     */
    private OpenAIMessage convertUserMessage(
            Msg msg, boolean hasMediaContent, Set<Integer> breakpointBlocks) {
        OpenAIMessage.Builder builder = OpenAIMessage.builder().role("user");

        if (msg.getName() != null) {
            builder.name(sanitizeName(msg.getName()));
        }

        List<ContentBlock> blocks = msg.getContent();
        if (blocks == null) {
            blocks = new ArrayList<>();
        }

        // Optimization: pure text fast path
        if (!hasMediaContent
                && breakpointBlocks.isEmpty()
                && !blocks.isEmpty()
                && blocks.size() == 1
                && blocks.get(0) instanceof TextBlock) {
            builder.content(((TextBlock) blocks.get(0)).getText());
            return builder.build();
        }

        // Multi-modal or block-breakpoint path: build ContentPart list
        List<OpenAIContentPart> contentParts = convertContentBlocks(blocks, breakpointBlocks);

        if (!contentParts.isEmpty()) {
            builder.content(contentParts);
        } else {
            // Avoid sending null content to OpenAI API
            builder.content("");
        }

        return builder.build();
    }

    /**
     * Convert content blocks to OpenAI content parts.
     *
     * @param blocks List of content blocks
     * @param breakpointBlocks 0-based block indices to mark with explicit breakpoints
     * @return List of OpenAI content parts
     */
    private List<OpenAIContentPart> convertContentBlocks(
            List<ContentBlock> blocks, Set<Integer> breakpointBlocks) {
        List<OpenAIContentPart> contentParts = new ArrayList<>();

        for (int i = 0; i < blocks.size(); i++) {
            ContentBlock block = blocks.get(i);
            int sizeBefore = contentParts.size();
            if (block instanceof TextBlock tb) {
                contentParts.add(OpenAIContentPart.text(tb.getText()));
            } else if (block instanceof ImageBlock ib) {
                try {
                    Source source = ib.getSource();
                    if (source == null) {
                        log.warn("ImageBlock has null source, skipping");
                        continue;
                    }
                    String imageUrl = convertImageSourceToUrl(source);
                    contentParts.add(OpenAIContentPart.imageUrl(imageUrl));
                } catch (Exception e) {
                    String errorMsg =
                            e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    log.warn("Failed to process ImageBlock: {}", errorMsg);
                    contentParts.add(
                            OpenAIContentPart.text(
                                    "[Image - processing failed: " + errorMsg + "]"));
                }
            } else if (block instanceof AudioBlock ab) {
                try {
                    // OpenAI expects base64 audio in input_audio format
                    Source source = ab.getSource();
                    if (source == null) {
                        log.warn("AudioBlock has null source, using placeholder");
                        contentParts.add(OpenAIContentPart.text("[Audio - source missing]"));
                        continue;
                    }
                    if (source instanceof Base64Source b64) {
                        String audioData = b64.getData();
                        if (audioData == null || audioData.isEmpty()) {
                            log.warn("Base64Source has null or empty data, using placeholder");
                            contentParts.add(OpenAIContentPart.text("[Audio - data missing]"));
                            continue;
                        }
                        String mediaType = b64.getMediaType();
                        String format = mediaType != null ? detectAudioFormat(mediaType) : "wav";
                        if (format == null) {
                            log.debug("Audio format detection returned null, defaulting to wav");
                            format = "wav";
                        }
                        contentParts.add(OpenAIContentPart.inputAudio(audioData, format));
                    } else if (source instanceof URLSource urlSource) {
                        // For URL-based audio, we need to add as text since OpenAI
                        // input_audio requires base64
                        String url = urlSource.getUrl();
                        if (url == null || url.isEmpty()) {
                            log.warn("URLSource has null or empty URL, using placeholder");
                            contentParts.add(OpenAIContentPart.text("[Audio URL - missing]"));
                            continue;
                        }
                        log.warn("URL-based audio not directly supported, using text reference");
                        contentParts.add(OpenAIContentPart.text("[Audio URL: " + url + "]"));
                    } else {
                        log.warn(
                                "Unknown audio source type: {}", source.getClass().getSimpleName());
                        contentParts.add(
                                OpenAIContentPart.text("[Audio - unsupported source type]"));
                    }
                } catch (Exception e) {
                    String errorMsg =
                            e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    log.warn("Failed to process AudioBlock: {}", errorMsg, e);
                    contentParts.add(
                            OpenAIContentPart.text(
                                    "[Audio - processing failed: " + errorMsg + "]"));
                }
            } else if (block instanceof HintBlock hb) {
                contentParts.add(OpenAIContentPart.text(hb.getHint()));
            } else if (block instanceof ThinkingBlock) {
                log.debug("Skipping ThinkingBlock when formatting for OpenAI");
            } else if (block instanceof VideoBlock vb) {
                try {
                    Source source = vb.getSource();
                    if (source == null) {
                        log.warn("VideoBlock has null source, skipping");
                        continue;
                    }
                    String videoUrl = convertVideoSourceToUrl(source);
                    contentParts.add(OpenAIContentPart.videoUrl(videoUrl));
                } catch (Exception e) {
                    String errorMsg =
                            e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    log.warn("Failed to process VideoBlock: {}", errorMsg);
                    contentParts.add(
                            OpenAIContentPart.text(
                                    "[Video - processing failed: " + errorMsg + "]"));
                }
            } else if (block instanceof DataBlock db) {
                try {
                    Source source = db.getSource();
                    if (source == null) {
                        log.warn("DataBlock has null source, skipping");
                        continue;
                    }
                    String mimeType = MediaUtils.resolveMimeType(source);
                    if (mimeType.startsWith("image/")) {
                        contentParts.add(
                                OpenAIContentPart.imageUrl(convertImageSourceToUrl(source)));
                    } else if (mimeType.startsWith("video/")) {
                        contentParts.add(
                                OpenAIContentPart.videoUrl(convertVideoSourceToUrl(source)));
                    } else if (mimeType.startsWith("audio/")) {
                        if (source instanceof Base64Source b64) {
                            String format = detectAudioFormat(b64.getMediaType());
                            contentParts.add(OpenAIContentPart.inputAudio(b64.getData(), format));
                        } else {
                            log.warn(
                                    "URL-based audio DataBlock not supported by OpenAI input_audio;"
                                            + " using text reference");
                            contentParts.add(
                                    OpenAIContentPart.text(
                                            "[Audio URL: " + ((URLSource) source).getUrl() + "]"));
                        }
                    } else {
                        log.warn("DataBlock has unroutable MIME type '{}', skipping", mimeType);
                        contentParts.add(
                                OpenAIContentPart.text(
                                        "[Media - unsupported MIME type: " + mimeType + "]"));
                    }
                } catch (Exception e) {
                    String errorMsg =
                            e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    log.warn("Failed to process DataBlock: {}", errorMsg);
                    contentParts.add(
                            OpenAIContentPart.text(
                                    "[Media - processing failed: " + errorMsg + "]"));
                }
            } else if (block instanceof DocumentBlock db) {
                log.warn(
                        "DocumentBlock is not supported by OpenAI; sending a text reference"
                                + " instead of '{}'",
                        db.getName() != null ? db.getName() : db.getId());
                contentParts.add(OpenAIContentPart.text(DocumentReferenceRenderer.render(db)));
            } else if (block instanceof ToolUseBlock) {
                log.warn("ToolUseBlock is not supported in user messages");
            } else if (block instanceof ToolResultBlock) {
                log.warn("ToolResultBlock is not supported in user messages");
            }
            if (breakpointBlocks.contains(i) && contentParts.size() > sizeBefore) {
                contentParts
                        .get(contentParts.size() - 1)
                        .setPromptCacheBreakpoint(OpenAIBaseFormatter.EXPLICIT_CACHE_BREAKPOINT);
            }
        }
        return contentParts;
    }

    /**
     * Convert assistant message with support for tool calls.
     *
     * @param msg The assistant message
     * @return OpenAIMessage
     */
    private OpenAIMessage convertAssistantMessage(Msg msg, Set<Integer> breakpointBlocks) {
        OpenAIMessage.Builder builder = OpenAIMessage.builder().role("assistant");

        if (breakpointBlocks.isEmpty()) {
            // returnDirect tool deliveries put documents on assistant turns; the history keeps a
            // reference there instead of losing the attachment.
            String textContent = extractTextWithDocumentReferences(msg);
            // Qwen3 and similar models in thinking mode may produce assistant messages with
            // reasoning_content + tool_calls but null content. Due to @JsonInclude(NON_NULL),
            // a null content would be omitted from the JSON, causing strict OpenAI-compatible
            // APIs (e.g. vLLM) to reject with "Field required: input.messages.N.content".
            // Always ensure content is present — use the actual text or fall back to "".
            if (textContent != null && !textContent.isEmpty()) {
                builder.content(textContent);
            } else {
                builder.content("");
            }
        } else {
            List<ContentBlock> blocks = msg.getContent();
            List<OpenAIContentPart> parts = new ArrayList<>();
            if (blocks != null) {
                for (int i = 0; i < blocks.size(); i++) {
                    ContentBlock block = blocks.get(i);
                    OpenAIContentPart part = null;
                    if (block instanceof TextBlock tb) {
                        part = OpenAIContentPart.text(tb.getText());
                    } else if (block instanceof HintBlock hb) {
                        part = OpenAIContentPart.text(hb.getHint());
                    } else if (block instanceof DocumentBlock db) {
                        part = OpenAIContentPart.text(DocumentReferenceRenderer.render(db));
                    }
                    if (part != null) {
                        if (breakpointBlocks.contains(i)) {
                            part.setPromptCacheBreakpoint(
                                    OpenAIBaseFormatter.EXPLICIT_CACHE_BREAKPOINT);
                        }
                        parts.add(part);
                    }
                }
            }
            if (!parts.isEmpty()) {
                builder.content(parts);
            } else {
                builder.content("");
            }
        }

        // Handle ThinkingBlock for reasoning models (e.g. Gemini via OpenRouter)
        // These models require reasoning content to be preserved in history
        ThinkingBlock thinkingBlock = msg.getFirstContentBlock(ThinkingBlock.class);
        if (thinkingBlock != null) {
            String thinking = thinkingBlock.getThinking();
            if (thinking != null && !thinking.isEmpty()) {
                builder.reasoningContent(thinking);
            }

            // Restore reasoning_details from ThinkingBlock metadata
            // This is needed for OpenRouter/Gemini models that use reasoning tokens
            if (thinkingBlock.getMetadata() != null) {
                Object detailsObj =
                        thinkingBlock.getMetadata().get(ThinkingBlock.METADATA_REASONING_DETAILS);
                if (detailsObj instanceof List<?> list && !list.isEmpty()) {
                    List<OpenAIReasoningDetail> details = new ArrayList<>();
                    for (Object item : list) {
                        OpenAIReasoningDetail detail = toRequestReasoningDetail(item);
                        if (detail != null) {
                            details.add(detail);
                        }
                    }
                    if (!details.isEmpty()) {
                        builder.reasoningDetails(details);
                    }
                }
            }
        }

        if (msg.getName() != null) {
            builder.name(sanitizeName(msg.getName()));
        }

        // Handle tool calls
        List<ToolUseBlock> toolBlocks = msg.getContentBlocks(ToolUseBlock.class);
        if (!toolBlocks.isEmpty()) {
            List<OpenAIToolCall> toolCalls = new ArrayList<>();

            // First pass: find any thought signature in the blocks
            String fallbackSignature = null;
            for (ToolUseBlock toolUse : toolBlocks) {
                if (toolUse.getMetadata() != null) {
                    String candidate =
                            toSignatureString(
                                    toolUse.getMetadata()
                                            .get(ToolUseBlock.METADATA_THOUGHT_SIGNATURE));
                    if (candidate != null) {
                        fallbackSignature = candidate;
                        break;
                    }
                }
            }

            for (ToolUseBlock toolUse : toolBlocks) {
                String toolId = toolUse.getId();
                String toolName = toolUse.getName();
                if (toolId == null || toolName == null) {
                    log.warn("ToolUseBlock has null id or name, skipping");
                    continue;
                }

                String argsJson = JsonUtils.resolveToolCallArgsJson(toolUse);

                // Add thought signature if present in metadata (required for Gemini)
                String signature = null;
                if (toolUse.getMetadata() != null) {
                    Object signatureObj =
                            toolUse.getMetadata().get(ToolUseBlock.METADATA_THOUGHT_SIGNATURE);
                    signature = toSignatureString(signatureObj);
                }

                // Fallback to shared signature if missing
                if (signature == null) {
                    signature = fallbackSignature;
                }

                OpenAIFunction function = OpenAIFunction.of(toolName, argsJson);
                if (signature != null) {
                    function.setThoughtSignature(signature);
                }

                OpenAIToolCall.Builder toolCallBuilder =
                        OpenAIToolCall.builder().id(toolId).type("function").function(function);

                toolCalls.add(toolCallBuilder.build());

                log.debug(
                        "Formatted assistant tool call: id={}, name={}, hasSignature={}",
                        toolId,
                        toolName,
                        signature != null);
            }
            builder.toolCalls(toolCalls);
        }

        return builder.build();
    }

    /**
     * Extract text and append one reference per document carried by the message.
     *
     * @param msg The message to extract content from
     * @return Text with document references
     */
    private String extractTextWithDocumentReferences(Msg msg) {
        String textContent = textExtractor.apply(msg);
        String references =
                msg.getContentBlocks(DocumentBlock.class).stream()
                        .map(DocumentReferenceRenderer::render)
                        .collect(Collectors.joining("\n"));
        if (references.isEmpty()) {
            return textContent;
        }
        return textContent == null || textContent.isEmpty()
                ? references
                : textContent + "\n" + references;
    }

    /**
     * Convert tool result message.
     *
     * @param msg The tool result message
     * @return OpenAIMessage
     */
    private OpenAIMessage convertToolMessage(Msg msg, Set<Integer> breakpointBlocks) {
        var results = msg.getContentBlocks(ToolResultBlock.class);
        if (results.size() > 1) {
            throw new IllegalArgumentException(
                    "Multiple tool results require OpenAIChatFormatter.format(List) to preserve"
                            + " every tool_call_id");
        }
        ToolResultBlock result = results.isEmpty() ? null : results.get(0);
        String toolCallId =
                result != null && result.getId() != null
                        ? result.getId()
                        : "tool_call_" + System.currentTimeMillis();

        OpenAIMessage.Builder builder = OpenAIMessage.builder().role("tool").toolCallId(toolCallId);

        if (result != null && hasMediaContent(result.getOutput())) {
            List<OpenAIContentPart> parts = convertContentBlocks(result.getOutput(), Set.of());
            builder.content(parts);
        } else {
            // Use provided converter for text-only or fallback
            String content;
            if (result != null) {
                content = toolResultConverter.apply(result.getOutput());
            } else {
                content = extractTextWithDocumentReferences(msg);
            }
            if (content == null) {
                content = "";
            }
            builder.content(content);
        }

        OpenAIMessage message = builder.build();
        if (result != null
                && result.getOutput() != null
                && !result.getOutput().isEmpty()
                && breakpointBlocks.contains(msg.getContent().indexOf(result))
                && (!(message.getContent() instanceof List<?> parts) || !parts.isEmpty())) {
            OpenAIBaseFormatter.setPromptCacheBreakpointOnContent(message);
        }
        return message;
    }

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
     * Normalizes a thought signature metadata value to a Base64 string.
     *
     * <p>Signatures are produced as {@code byte[]} by some model parsers and as Base64 strings by
     * others; after a JSON state persistence round-trip a {@code byte[]} signature is restored as
     * a Base64 {@code String}. Both forms are accepted here.
     *
     * @param signature the raw metadata value
     * @return the Base64 string form, or {@code null} if no usable signature is present
     */
    private static String toSignatureString(Object signature) {
        if (signature instanceof String s && !s.isEmpty()) {
            return s;
        }
        if (signature instanceof byte[] bytes && bytes.length > 0) {
            return Base64.getEncoder().encodeToString(bytes);
        }
        return null;
    }

    /**
     * Copies an {@link OpenAIReasoningDetail} from metadata for a request.
     *
     * <p>After a JSON state persistence round-trip the typed detail object is restored as a {@code
     * LinkedHashMap}, so it is converted back to its typed form here.
     *
     * <p>The streaming index is omitted from the request copy because strict compatible APIs reject
     * it in message history. The original metadata retains the index for streaming and persistence.
     *
     * @param value the raw metadata value
     * @return the request detail, or {@code null} if it cannot be restored
     */
    private static OpenAIReasoningDetail toRequestReasoningDetail(Object value) {
        OpenAIReasoningDetail detail;
        if (value instanceof OpenAIReasoningDetail typedDetail) {
            detail = typedDetail;
        } else if (value instanceof Map<?, ?>) {
            try {
                detail = JsonUtils.getJsonCodec().convertValue(value, OpenAIReasoningDetail.class);
            } catch (RuntimeException e) {
                log.warn("Failed to restore reasoning detail from metadata", e);
                return null;
            }
        } else {
            return null;
        }
        OpenAIReasoningDetail requestDetail = new OpenAIReasoningDetail();
        requestDetail.setId(detail.getId());
        requestDetail.setType(detail.getType());
        requestDetail.setData(detail.getData());
        requestDetail.setText(detail.getText());
        requestDetail.setFormat(detail.getFormat());
        return requestDetail;
    }

    /**
     * Convert image Source to URL string for OpenAI API.
     *
     * @param source The Source to convert
     * @return URL string (either a URL or base64 data URI)
     * @throws IllegalArgumentException if source is null or of unknown type
     */
    private String convertImageSourceToUrl(Source source) {
        return OpenAIConverterUtils.convertImageSourceToUrl(source);
    }

    /**
     * Convert video Source to URL string for OpenAI API.
     *
     * @param source The Source to convert
     * @return URL string (either a URL or base64 data URI)
     * @throws IllegalArgumentException if source is null or of unknown type
     */
    private String convertVideoSourceToUrl(Source source) {
        return OpenAIConverterUtils.convertVideoSourceToUrl(source);
    }

    /**
     * Detect audio format from media type.
     *
     * @param mediaType The media type (e.g., "audio/wav")
     * @return The format string (e.g., "wav")
     */
    private String detectAudioFormat(String mediaType) {
        return OpenAIConverterUtils.detectAudioFormat(mediaType);
    }

    /** Sanitizes a message name to satisfy OpenAI's {@code ^[a-zA-Z0-9_-]{1,64}$} constraint. */
    static String sanitizeName(String name) {
        String sanitized = OPENAI_NAME_ILLEGAL_CHARS.matcher(name).replaceAll("_");
        if (sanitized.length() > 64) {
            sanitized = sanitized.substring(0, 64);
        }
        return sanitized.isEmpty() ? "agent" : sanitized;
    }

    private static final Pattern OPENAI_NAME_ILLEGAL_CHARS = Pattern.compile("[^a-zA-Z0-9_-]");

    /**
     * Apply cache_control from Msg metadata to the converted OpenAIMessage.
     *
     * @param msg the source message with metadata
     * @param result the converted OpenAI message
     */
    void applyCacheControlFromMetadata(Msg msg, OpenAIMessage result) {
        if (Boolean.TRUE.equals(OpenAIBaseFormatter.cacheControlDirective(msg))) {
            OpenAIBaseFormatter.setCacheControlOnContent(result);
        }
    }
}
