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
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.TextBlockParam;
import com.anthropic.models.messages.ToolResultBlockParam;
import com.anthropic.models.messages.ToolUseBlockParam;
import io.agentscope.core.internal.PromptCacheMetadata;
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
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.search.ToolSearchTool;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Converts AgentScope Msg objects to Anthropic SDK MessageParam types.
 *
 * <p>This class handles all message role conversions including system, user, assistant, and tool
 * messages. It supports multimodal content (text, images) and tool calling functionality.
 *
 * <p>Important: In Anthropic API, only the first message can be a system message. Non-first system
 * messages are converted to user messages.
 */
public class AnthropicMessageConverter {

    private static final Logger log = LoggerFactory.getLogger(AnthropicMessageConverter.class);
    private static final AnthropicServerToolHelper SERVER_TOOL_HELPER =
            AnthropicServerToolHelper.instance();

    private final AnthropicMediaConverter mediaConverter;
    private final Function<List<ContentBlock>, String> toolResultConverter;

    /**
     * Create an AnthropicMessageConverter with required dependency functions.
     *
     * @param toolResultConverter Function to convert tool result blocks to strings
     */
    public AnthropicMessageConverter(Function<List<ContentBlock>, String> toolResultConverter) {
        this.mediaConverter = new AnthropicMediaConverter();
        this.toolResultConverter = toolResultConverter;
    }

    /**
     * Convert messages while preserving assistant tool batches and grouping consecutive client
     * tool results in one user message, before any accompanying text or media.
     *
     * @param messages The messages to convert
     * @return List of MessageParam for Anthropic API
     */
    public List<MessageParam> convert(List<Msg> messages) {
        return convert(messages, AnthropicBaseFormatter.EPHEMERAL_CACHE_CONTROL, null);
    }

    /**
     * Convert messages while preserving assistant tool batches, grouping consecutive client tool
     * results, and applying manual cache breakpoints ({@code CACHE_BREAKPOINT_BLOCKS} / {@code
     * CACHE_CONTROL}) with the specified cache control marker.
     *
     * @param messages The messages to convert
     * @param cacheControl Cache control marker for manual breakpoints (null defaults to ephemeral)
     * @return List of MessageParam for Anthropic API
     */
    public List<MessageParam> convert(List<Msg> messages, CacheControlEphemeral cacheControl) {
        return convert(messages, cacheControl, null);
    }

    List<MessageParam> convert(
            List<Msg> messages, CacheControlEphemeral cacheControl, List<Boolean> cacheDirectives) {
        CacheControlEphemeral effectiveCache =
                cacheControl != null
                        ? cacheControl
                        : AnthropicBaseFormatter.EPHEMERAL_CACHE_CONTROL;
        List<MessageParam> result = new ArrayList<>();

        for (int i = 0; i < messages.size(); ) {
            Msg msg = messages.get(i);
            Set<Integer> breakpointBlocks = PromptCacheMetadata.resolveBreakpointBlocks(msg);
            boolean markEnd =
                    cacheDirectives == null
                            && Boolean.TRUE.equals(
                                    AnthropicBaseFormatter.cacheControlDirective(msg));
            if (!hasClientToolResults(msg)) {
                MessageParam param =
                        convertMessageContent(
                                msg,
                                msg.getContent(),
                                null,
                                effectiveCache,
                                breakpointBlocks,
                                markEnd);
                if (param != null) {
                    result.add(param);
                    if (cacheDirectives != null) {
                        cacheDirectives.add(AnthropicBaseFormatter.messageCacheDirective(msg));
                    }
                }
                i++;
                continue;
            }

            List<ContentBlockParam> toolResults = new ArrayList<>();
            List<ContentBlockParam> trailingContent = new ArrayList<>();
            Boolean mergedDirective = null;
            int end = i;
            do {
                msg = messages.get(end);
                Boolean directive = AnthropicBaseFormatter.cacheControlDirective(msg);
                if (directive != null) {
                    mergedDirective = directive;
                }
                Set<Integer> msgBreakpoints = PromptCacheMetadata.resolveBreakpointBlocks(msg);
                boolean msgMarkEnd = cacheDirectives == null && Boolean.TRUE.equals(directive);
                List<ContentBlock> rawBlocks =
                        msg.getContent() != null ? msg.getContent() : List.of();
                List<ContentBlock> nonToolBlocks = new ArrayList<>();
                List<Integer> nonToolIndices = new ArrayList<>();
                int lastToolResultIdx = -1;
                for (int bIdx = 0; bIdx < rawBlocks.size(); bIdx++) {
                    ContentBlock block = rawBlocks.get(bIdx);
                    if (block instanceof ToolResultBlock tr && !tr.isServerTool()) {
                        ContentBlockParam trParam = convertToolResult(tr);
                        if (msgBreakpoints.contains(bIdx)) {
                            trParam =
                                    AnthropicBaseFormatter.withCacheControl(
                                            trParam, effectiveCache);
                        }
                        toolResults.add(trParam);
                        lastToolResultIdx = toolResults.size() - 1;
                    } else {
                        nonToolBlocks.add(block);
                        nonToolIndices.add(bIdx);
                    }
                }
                MessageParam regular =
                        convertMessageContent(
                                msg,
                                nonToolBlocks,
                                nonToolIndices,
                                effectiveCache,
                                msgBreakpoints,
                                msgMarkEnd);
                if (regular != null) {
                    if (msg.getRole() == MsgRole.ASSISTANT) {
                        result.add(regular);
                        if (cacheDirectives != null) {
                            // Defer the source message directive to its final tool-result message.
                            boolean excluded =
                                    Boolean.FALSE.equals(directive)
                                            || PromptCacheMetadata.isThinkingOnly(nonToolBlocks);
                            cacheDirectives.add(excluded ? Boolean.FALSE : null);
                        }
                    } else {
                        trailingContent.addAll(regular.content().asContentBlockParams());
                    }
                } else if (msgMarkEnd && lastToolResultIdx >= 0) {
                    ContentBlockParam marked =
                            AnthropicBaseFormatter.withCacheControl(
                                    toolResults.get(lastToolResultIdx), effectiveCache);
                    if (marked != null) {
                        toolResults.set(lastToolResultIdx, marked);
                    }
                }
                end++;
            } while (end < messages.size()
                    && messages.get(end).getRole() != MsgRole.ASSISTANT
                    && hasClientToolResults(messages.get(end)));
            i = end;

            toolResults.addAll(trailingContent);
            result.add(MessageParam.ofUserOfContentBlockParams(toolResults));
            if (cacheDirectives != null) {
                cacheDirectives.add(mergedDirective);
            }
        }
        return result;
    }

    private boolean hasClientToolResults(Msg msg) {
        return msg.getContentBlocks(ToolResultBlock.class).stream()
                .anyMatch(toolResult -> !toolResult.isServerTool());
    }

    /**
     * Convert message content to MessageParam, optionally attaching manual cache_control markers.
     */
    private MessageParam convertMessageContent(
            Msg msg,
            List<ContentBlock> blocks,
            List<Integer> originalIndices,
            CacheControlEphemeral cacheControl,
            Set<Integer> breakpointBlocks,
            boolean markEnd) {
        List<ContentBlockParam> contentBlocks = new ArrayList<>();

        for (int idx = 0; idx < blocks.size(); idx++) {
            ContentBlock block = blocks.get(idx);
            int origIdx = originalIndices != null ? originalIndices.get(idx) : idx;
            ContentBlockParam converted = null;
            if (block instanceof TextBlock tb) {
                converted = ContentBlockParam.ofText(convertTextBlock(tb));
            } else if (block instanceof HintBlock hb) {
                converted =
                        ContentBlockParam.ofText(
                                TextBlockParam.builder().text(hb.getHint()).build());
            } else if (block instanceof ThinkingBlock thinkingBlock) {
                converted =
                        ContentBlockParam.ofText(
                                TextBlockParam.builder().text(thinkingBlock.getThinking()).build());
            } else if (block instanceof ImageBlock ib) {
                try {
                    ImageBlockParam imageParam = mediaConverter.convertImageBlock(ib);
                    converted = ContentBlockParam.ofImage(imageParam);
                } catch (Exception e) {
                    log.warn("Failed to process ImageBlock: {}", e.getMessage());
                    converted =
                            ContentBlockParam.ofText(
                                    TextBlockParam.builder()
                                            .text(
                                                    "[Image - processing failed: "
                                                            + e.getMessage()
                                                            + "]")
                                            .build());
                }
            } else if (block instanceof DataBlock db) {
                try {
                    ImageBlockParam imageParam = mediaConverter.convertDataBlock(db);
                    converted = ContentBlockParam.ofImage(imageParam);
                } catch (Exception e) {
                    log.warn("Failed to process DataBlock: {}", e.getMessage());
                    converted =
                            ContentBlockParam.ofText(
                                    TextBlockParam.builder()
                                            .text(
                                                    "[Media - processing failed: "
                                                            + e.getMessage()
                                                            + "]")
                                            .build());
                }
            } else if (block instanceof DocumentBlock db) {
                try {
                    converted =
                            ContentBlockParam.ofDocument(mediaConverter.convertDocumentBlock(db));
                } catch (Exception e) {
                    throw new IllegalArgumentException(
                            "Failed to process DocumentBlock: " + db.getId(), e);
                }
            } else if (block instanceof ToolUseBlock tub) {
                if (tub.isServerTool()) {
                    // Server tool calls are echoed back as server_tool_use blocks
                    converted =
                            ContentBlockParam.ofServerToolUse(SERVER_TOOL_HELPER.encodeUse(tub));
                } else {
                    converted =
                            ContentBlockParam.ofToolUse(
                                    ToolUseBlockParam.builder()
                                            .id(tub.getId())
                                            .name(tub.getName())
                                            .input(
                                                    AnthropicJson.from(
                                                            tub.getInput() != null
                                                                    ? tub.getInput()
                                                                    : Map.of()))
                                            .build());
                }
            } else if (block instanceof ToolResultBlock trb && trb.isServerTool()) {
                // Server tool results stay inline in the assistant message, echoed verbatim
                ContentBlockParam param = SERVER_TOOL_HELPER.encodeResult(trb);
                if (param != null) {
                    converted = param;
                }
            }
            // Client ToolResultBlock is handled separately in convert() method

            if (converted != null) {
                if (breakpointBlocks != null && breakpointBlocks.contains(origIdx)) {
                    ContentBlockParam marked =
                            AnthropicBaseFormatter.withCacheControl(converted, cacheControl);
                    converted = marked != null ? marked : converted;
                }
                contentBlocks.add(converted);
            }
        }

        if (contentBlocks.isEmpty()) {
            return null;
        }

        if (markEnd) {
            for (int k = contentBlocks.size() - 1; k >= 0; k--) {
                ContentBlockParam marked =
                        AnthropicBaseFormatter.withCacheControl(contentBlocks.get(k), cacheControl);
                if (marked != null) {
                    contentBlocks.set(k, marked);
                    break;
                }
            }
        }

        return msg.getRole() == MsgRole.ASSISTANT
                ? MessageParam.ofAssistantOfContentBlockParams(contentBlocks)
                : MessageParam.ofUserOfContentBlockParams(contentBlocks);
    }

    /**
     * Convert a client tool result to an Anthropic content block.
     */
    private ContentBlockParam convertToolResult(ToolResultBlock toolResult) {
        // Convert output to content blocks
        List<ToolResultBlockParam.Content.Block> blocks = new ArrayList<>();

        Object output = toolResult.getOutput();
        if (output == null) {
            blocks.add(
                    ToolResultBlockParam.Content.Block.ofText(
                            TextBlockParam.builder().text((String) null).build()));
        } else if (output instanceof List) {
            // Multi-block output
            List<?> outputList = (List<?>) output;
            for (Object item : outputList) {
                if (item instanceof ContentBlock cb) {
                    if (cb instanceof TextBlock tb) {
                        blocks.add(ToolResultBlockParam.Content.Block.ofText(convertTextBlock(tb)));
                    } else if (cb instanceof ImageBlock ib) {
                        try {
                            ImageBlockParam imageParam = mediaConverter.convertImageBlock(ib);
                            blocks.add(ToolResultBlockParam.Content.Block.ofImage(imageParam));
                        } catch (Exception e) {
                            log.warn("Failed to process ImageBlock in tool result: {}", e);
                        }
                    } else if (cb instanceof DataBlock db) {
                        try {
                            blocks.add(
                                    ToolResultBlockParam.Content.Block.ofImage(
                                            mediaConverter.convertDataBlock(db)));
                        } catch (Exception e) {
                            log.warn("Failed to process DataBlock in tool result: {}", e);
                        }
                    } else if (cb instanceof DocumentBlock db) {
                        try {
                            blocks.add(
                                    ToolResultBlockParam.Content.Block.ofDocument(
                                            mediaConverter.convertDocumentBlock(db)));
                        } catch (Exception e) {
                            log.warn("Failed to process DocumentBlock in tool result: {}", e);
                        }
                    }
                }
            }
        } else {
            // String output
            String outputStr =
                    output instanceof String
                            ? (String) output
                            : (output instanceof ContentBlock
                                    ? toolResultConverter.apply(List.of((ContentBlock) output))
                                    : output.toString());
            blocks.add(
                    ToolResultBlockParam.Content.Block.ofText(
                            TextBlockParam.builder().text(outputStr).build()));
        }

        if ("DEFERRED".equals(toolResult.getMetadata().get(ToolSearchTool.METADATA_MODE))
                && toolResult.getState() != ToolResultState.ERROR) {
            Object matches = toolResult.getMetadata().get(ToolSearchTool.METADATA_TOOLS);
            if (matches instanceof List<?> list) {
                for (Object match : list) {
                    if (match instanceof Map<?, ?> schema
                            && schema.get("name") instanceof String name) {
                        blocks.add(ToolResultBlockParam.Content.Block.ofToolReference(name));
                    }
                }
            }
        }

        // Create tool result block
        var resultBuilder =
                ToolResultBlockParam.builder()
                        .toolUseId(toolResult.getId())
                        .content(ToolResultBlockParam.Content.ofBlocks(blocks));
        switch (toolResult.getState()) {
            case ERROR, DENIED, INTERRUPTED -> resultBuilder.isError(true);
            default -> {}
        }
        ToolResultBlockParam toolResultParam = resultBuilder.build();

        return ContentBlockParam.ofToolResult(toolResultParam);
    }

    private TextBlockParam convertTextBlock(TextBlock textBlock) {
        return TextBlockParam.builder().text(textBlock.getText()).build();
    }

    /**
     * Extract system message content if present in the first message.
     */
    public String extractSystemMessage(List<Msg> messages) {
        List<String> textBlocks = extractSystemTextBlocks(messages);
        if (textBlocks.isEmpty()) {
            return null;
        }
        String joined = String.join("\n", textBlocks);
        return joined.isEmpty() ? null : joined;
    }

    /**
     * Extract leading system message text blocks in order, or an empty list if the first message is
     * not a {@link MsgRole#SYSTEM} message.
     */
    List<String> extractSystemTextBlocks(List<Msg> messages) {
        if (messages == null || messages.isEmpty()) {
            return List.of();
        }
        Msg first = messages.get(0);
        if (first.getRole() != MsgRole.SYSTEM) {
            return List.of();
        }
        List<String> blocks = new ArrayList<>();
        for (ContentBlock block : first.getContent()) {
            if (block instanceof TextBlock tb) {
                blocks.add(tb.getText());
            }
        }
        return blocks;
    }
}
