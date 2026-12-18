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
import io.agentscope.core.message.Source;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.message.VideoBlock;
import io.agentscope.extensions.model.openai.dto.OpenAIContentPart;
import io.agentscope.extensions.model.openai.dto.OpenAIMessage;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Merges multi-agent conversation messages for OpenAI HTTP API. Consolidates multiple agent
 * messages into single user messages with history tags.
 *
 * <p>This class combines all agent messages into a single user message with conversation history
 * wrapped in special tags. Images and audio are preserved as separate ContentParts.
 */
public class OpenAIConversationMerger {

    private static final Logger log = LoggerFactory.getLogger(OpenAIConversationMerger.class);

    private static final String HISTORY_START_TAG = "<history>";
    private static final String HISTORY_END_TAG = "</history>";

    private final String conversationHistoryPrompt;

    /**
     * Create an OpenAIConversationMerger with custom conversation history prompt.
     *
     * @param conversationHistoryPrompt The prompt to prepend before conversation history
     */
    public OpenAIConversationMerger(String conversationHistoryPrompt) {
        this.conversationHistoryPrompt = conversationHistoryPrompt;
    }

    /**
     * Merge conversation messages into a single OpenAIMessage.
     *
     * <p>This method combines all agent messages into a single user message with conversation
     * history wrapped in {@code <history>} tags. Images and audio are preserved as separate
     * ContentParts in the multimodal format.
     *
     * @param msgs List of conversation messages to merge
     * @param roleFormatter Function to format role labels (e.g., USER → "User")
     * @param toolResultConverter Function to convert tool result blocks to strings
     * @return Single merged OpenAIMessage for OpenAI API
     */
    public OpenAIMessage mergeToUserMessage(
            List<Msg> msgs,
            Function<Msg, String> roleFormatter,
            Function<List<ContentBlock>, String> toolResultConverter) {

        return mergeToUserMessage(
                msgs,
                roleFormatter,
                toolResultConverter,
                OpenAIBaseFormatter.hasAnyBlockBreakpoints(msgs));
    }

    OpenAIMessage mergeToUserMessage(
            List<Msg> msgs,
            Function<Msg, String> roleFormatter,
            Function<List<ContentBlock>, String> toolResultConverter,
            boolean preserveBoundaries) {
        // List to hold interleaved content parts (text and images/audio)
        List<OpenAIContentPart> allParts = new ArrayList<>();

        // Buffer for accumulating text segments
        StringBuilder textBuffer = new StringBuilder();
        textBuffer.append(conversationHistoryPrompt);
        textBuffer.append(HISTORY_START_TAG).append("\n");
        // 同一断点在首轮和追加历史后必须使用相同的说话人前缀。
        boolean includePrefix =
                msgs.size() > 1
                        || (preserveBoundaries
                                && msgs.stream()
                                        .anyMatch(
                                                msg ->
                                                        Boolean.TRUE.equals(
                                                                        OpenAIBaseFormatter
                                                                                .cacheControlDirective(
                                                                                        msg))
                                                                || !OpenAIBaseFormatter
                                                                        .resolveBreakpointBlocks(
                                                                                msg)
                                                                        .isEmpty()));
        for (Msg msg : msgs) {
            int partsBefore = allParts.size();
            int textBefore = textBuffer.length();
            Set<Integer> breakpointBlocks = OpenAIBaseFormatter.resolveBreakpointBlocks(msg);
            processMessage(
                    msg,
                    roleFormatter,
                    toolResultConverter,
                    textBuffer,
                    allParts,
                    includePrefix,
                    breakpointBlocks);
            if (preserveBoundaries
                    && Boolean.TRUE.equals(OpenAIBaseFormatter.cacheControlDirective(msg))
                    && (allParts.size() > partsBefore || textBuffer.length() > textBefore)) {
                flushTextWithBreakpoint(textBuffer, allParts, false);
                if (!allParts.isEmpty()) {
                    OpenAIContentPart lastPart = allParts.get(allParts.size() - 1);
                    if (lastPart.getCacheControl() == null
                            && lastPart.getPromptCacheBreakpoint() == null) {
                        lastPart.setCacheControl(Map.of("type", "ephemeral"));
                    }
                }
            }
        }
        textBuffer.append(HISTORY_END_TAG).append("\n");

        // Flush remaining text
        if (textBuffer.length() > 0) {
            allParts.add(OpenAIContentPart.text(textBuffer.toString()));
        }

        return OpenAIMessage.builder().role("user").content(allParts).build();
    }

    private void processMessage(
            Msg msg,
            Function<Msg, String> roleFormatter,
            Function<List<ContentBlock>, String> toolResultConverter,
            StringBuilder textBuffer,
            List<OpenAIContentPart> allParts,
            boolean includePrefix,
            Set<Integer> breakpointBlocks) {
        String agentName = msg.getName();

        // Process all blocks
        List<ContentBlock> blocks = msg.getContent();
        if (blocks == null) {
            blocks = new ArrayList<>();
        }
        for (int blockIndex = 0; blockIndex < blocks.size(); blockIndex++) {
            ContentBlock block = blocks.get(blockIndex);
            boolean markBreakpoint = breakpointBlocks.contains(blockIndex);
            int sizeBefore = allParts.size();
            boolean bufferedTextBlock = false;
            if (block instanceof TextBlock tb) {
                if (includePrefix) {
                    appendNamePrefix(textBuffer, agentName);
                }
                textBuffer.append(tb.getText()).append("\n");
                bufferedTextBlock = true;
            } else if (block instanceof HintBlock hb) {
                if (includePrefix) {
                    appendNamePrefix(textBuffer, agentName);
                }
                textBuffer.append(hb.getHint()).append("\n");
                bufferedTextBlock = true;

            } else if (block instanceof ImageBlock imageBlock) {
                // Flush existing text to a content part
                if (textBuffer.length() > 0) {
                    allParts.add(OpenAIContentPart.text(textBuffer.toString()));
                    textBuffer.setLength(0); // Clear buffer
                }

                // Process image
                try {
                    Source source = imageBlock.getSource();
                    if (source == null) {
                        log.warn("ImageBlock has null source, skipping");
                        if (includePrefix) {
                            appendNamePrefix(textBuffer, agentName);
                        }
                        textBuffer.append("[Image - null source]\n");
                        bufferedTextBlock = true;
                    } else {
                        String imageUrl = convertImageSourceToUrl(source);
                        allParts.add(OpenAIContentPart.imageUrl(imageUrl));
                    }
                } catch (Exception e) {
                    String errorMsg =
                            e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    log.warn("Failed to process ImageBlock: {}", errorMsg);
                    if (includePrefix) {
                        appendNamePrefix(textBuffer, agentName);
                    }
                    textBuffer
                            .append("[Image - processing failed: ")
                            .append(errorMsg)
                            .append("]\n");
                    bufferedTextBlock = true;
                }

            } else if (block instanceof VideoBlock videoBlock) {
                // Flush existing text to a content part
                if (textBuffer.length() > 0) {
                    allParts.add(OpenAIContentPart.text(textBuffer.toString()));
                    textBuffer.setLength(0); // Clear buffer
                }

                // Process video
                try {
                    Source source = videoBlock.getSource();
                    if (source == null) {
                        log.warn("VideoBlock has null source, skipping");
                        if (includePrefix) {
                            appendNamePrefix(textBuffer, agentName);
                        }
                        textBuffer.append("[Video - null source]\n");
                        bufferedTextBlock = true;
                    } else {
                        String videoUrl = convertVideoSourceToUrl(source);
                        allParts.add(OpenAIContentPart.videoUrl(videoUrl));
                    }
                } catch (Exception e) {
                    String errorMsg =
                            e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    log.warn("Failed to process VideoBlock: {}", errorMsg);
                    if (includePrefix) {
                        appendNamePrefix(textBuffer, agentName);
                    }
                    textBuffer
                            .append("[Video - processing failed: ")
                            .append(errorMsg)
                            .append("]\n");
                    bufferedTextBlock = true;
                }

            } else if (block instanceof AudioBlock audioBlock) {
                // Flush existing text
                if (textBuffer.length() > 0) {
                    allParts.add(OpenAIContentPart.text(textBuffer.toString()));
                    textBuffer.setLength(0);
                }

                // Process audio
                try {
                    Source source = audioBlock.getSource();
                    if (source == null) {
                        log.warn("AudioBlock has null source, skipping");
                        if (includePrefix) {
                            appendNamePrefix(textBuffer, agentName);
                        }
                        textBuffer.append("[Audio - null source]\n");
                        bufferedTextBlock = true;
                    } else if (source instanceof Base64Source b64) {
                        String audioData = b64.getData();
                        if (audioData == null || audioData.isEmpty()) {
                            log.warn("Base64Source has null or empty data, skipping");
                            if (includePrefix) {
                                appendNamePrefix(textBuffer, agentName);
                            }
                            textBuffer.append("[Audio - null or empty data]\n");
                            bufferedTextBlock = true;
                        } else {
                            String format = detectAudioFormat(b64.getMediaType());
                            allParts.add(OpenAIContentPart.inputAudio(audioData, format));
                        }
                    } else if (source instanceof URLSource urlSource) {
                        String url = urlSource.getUrl();
                        if (url == null || url.isEmpty()) {
                            log.warn("URLSource has null or empty URL, skipping");
                            if (includePrefix) {
                                appendNamePrefix(textBuffer, agentName);
                            }
                            textBuffer.append("[Audio - null or empty URL]\n");
                            bufferedTextBlock = true;
                        } else {
                            log.warn(
                                    "URL-based audio not directly supported, using text"
                                            + " reference");
                            if (includePrefix) {
                                appendNamePrefix(textBuffer, agentName);
                            }
                            textBuffer.append("[Audio URL: ").append(url).append("]\n");
                            bufferedTextBlock = true;
                        }
                    } else {
                        log.warn("Unknown audio source type: {}", source.getClass());
                        if (includePrefix) {
                            appendNamePrefix(textBuffer, agentName);
                        }
                        textBuffer.append("[Audio - unsupported source type]\n");
                        bufferedTextBlock = true;
                    }
                } catch (Exception e) {
                    String errorMsg =
                            e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    log.warn("Failed to process AudioBlock: {}", errorMsg);
                    appendNamePrefix(textBuffer, agentName);
                    textBuffer
                            .append("[Audio - processing failed: ")
                            .append(errorMsg)
                            .append("]\n");
                    bufferedTextBlock = true;
                }

            } else if (block instanceof DataBlock db) {
                // Flush existing text
                if (textBuffer.length() > 0) {
                    allParts.add(OpenAIContentPart.text(textBuffer.toString()));
                    textBuffer.setLength(0);
                }

                try {
                    Source source = db.getSource();
                    if (source == null) {
                        log.warn("DataBlock has null source, skipping");
                        if (includePrefix) {
                            appendNamePrefix(textBuffer, agentName);
                        }
                        textBuffer.append("[Data - null source]\n");
                        bufferedTextBlock = true;
                    } else {
                        String mimeType = MediaUtils.resolveMimeType(source);
                        if (mimeType.startsWith("image/")) {
                            allParts.add(
                                    OpenAIContentPart.imageUrl(convertImageSourceToUrl(source)));
                        } else if (mimeType.startsWith("video/")) {
                            allParts.add(
                                    OpenAIContentPart.videoUrl(convertVideoSourceToUrl(source)));
                        } else if (mimeType.startsWith("audio/")) {
                            if (source instanceof Base64Source b64) {
                                String format = detectAudioFormat(b64.getMediaType());
                                allParts.add(OpenAIContentPart.inputAudio(b64.getData(), format));
                            } else {
                                if (includePrefix) {
                                    appendNamePrefix(textBuffer, agentName);
                                }
                                textBuffer
                                        .append("[Audio URL: ")
                                        .append(((URLSource) source).getUrl())
                                        .append("]\n");
                                bufferedTextBlock = true;
                            }
                        } else {
                            if (includePrefix) {
                                appendNamePrefix(textBuffer, agentName);
                            }
                            textBuffer
                                    .append("[Media - unsupported MIME type: ")
                                    .append(mimeType)
                                    .append("]\n");
                            bufferedTextBlock = true;
                        }
                    }
                } catch (Exception e) {
                    String errorMsg =
                            e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    log.warn("Failed to process DataBlock: {}", errorMsg);
                    if (includePrefix) {
                        appendNamePrefix(textBuffer, agentName);
                    }
                    textBuffer
                            .append("[Media - processing failed: ")
                            .append(errorMsg)
                            .append("]\n");
                    bufferedTextBlock = true;
                }

            } else if (block instanceof DocumentBlock doc) {
                if (includePrefix) {
                    appendNamePrefix(textBuffer, agentName);
                }
                textBuffer.append(DocumentReferenceRenderer.render(doc)).append("\n");
                bufferedTextBlock = true;

            } else if (block instanceof ThinkingBlock thinkingBlock) {
                // Include ThinkingBlock in conversation history for models that support reasoning
                if (includePrefix) {
                    appendNamePrefix(textBuffer, agentName);
                    String thinking = thinkingBlock.getThinking();
                    if (thinking != null && !thinking.isEmpty()) {
                        textBuffer.append("[Thinking]: ").append(thinking).append("\n");
                        bufferedTextBlock = true;
                    }
                } else {
                    String thinking = thinkingBlock.getThinking();
                    if (thinking != null && !thinking.isEmpty()) {
                        textBuffer.append("[Thinking]: ").append(thinking).append("\n");
                        bufferedTextBlock = true;
                    }
                }
            } else if (block instanceof ToolResultBlock toolResult) {
                // Use provided converter to handle multimodal content in tool results
                String resultText = toolResultConverter.apply(toolResult.getOutput());
                String finalResultText =
                        (resultText != null && !resultText.isEmpty())
                                ? resultText
                                : "[Empty tool result]";

                // For tool results, format as: name (tool_name): result
                textBuffer.append(agentName);
                textBuffer
                        .append(" (")
                        .append(toolResult.getName())
                        .append("): ")
                        .append(finalResultText)
                        .append("\n");
                bufferedTextBlock = true;
            }
            if (markBreakpoint) {
                if (bufferedTextBlock) {
                    flushTextWithBreakpoint(textBuffer, allParts, true);
                } else if (allParts.size() > sizeBefore) {
                    allParts.get(allParts.size() - 1)
                            .setPromptCacheBreakpoint(
                                    OpenAIBaseFormatter.EXPLICIT_CACHE_BREAKPOINT);
                }
            }
        }
    }

    private void flushTextWithBreakpoint(
            StringBuilder textBuffer, List<OpenAIContentPart> allParts, boolean breakpoint) {
        if (textBuffer.length() > 0) {
            OpenAIContentPart part = OpenAIContentPart.text(textBuffer.toString());
            if (breakpoint) {
                part.setPromptCacheBreakpoint(OpenAIBaseFormatter.EXPLICIT_CACHE_BREAKPOINT);
            }
            allParts.add(part);
            textBuffer.setLength(0);
        }
    }

    private void appendNamePrefix(StringBuilder buffer, String agentName) {
        if (agentName != null && !agentName.isEmpty()) {
            buffer.append(agentName).append(": ");
        }
    }

    /** Convert image Source to URL string for OpenAI API. */
    private String convertImageSourceToUrl(Source source) {
        return OpenAIConverterUtils.convertImageSourceToUrl(source);
    }

    /** Convert video Source to URL string for OpenAI API. */
    private String convertVideoSourceToUrl(Source source) {
        return OpenAIConverterUtils.convertVideoSourceToUrl(source);
    }

    /** Detect audio format from media type. */
    private String detectAudioFormat(String mediaType) {
        return OpenAIConverterUtils.detectAudioFormat(mediaType);
    }
}
