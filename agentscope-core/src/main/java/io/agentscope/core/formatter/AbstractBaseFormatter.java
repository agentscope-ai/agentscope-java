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
package io.agentscope.core.formatter;

import io.agentscope.core.internal.PromptCacheMetadata;
import io.agentscope.core.message.AudioBlock;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.FileIdSource;
import io.agentscope.core.message.HintBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.Source;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.message.VideoBlock;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.tracing.TracerRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Abstract base formatter providing common functionality for all formatter implementations.
 *
 * <p>This class contains shared logic across all formatters including:
 * <ul>
 *   <li>Text content extraction (with ThinkingBlock filtering)
 *   <li>Media content detection
 *   <li>Role label formatting
 *   <li>Shared ObjectMapper instance
 * </ul>
 *
 * @param <TReq>    Provider-specific request message type
 * @param <TResp>   Provider-specific response type
 * @param <TParams> Provider-specific request parameters builder type
 */
public abstract class AbstractBaseFormatter<TReq, TResp, TParams>
        implements Formatter<TReq, TResp, TParams> {

    private static final Logger log = LoggerFactory.getLogger(AbstractBaseFormatter.class);

    /**
     * Format AgentScope messages to provider-specific request format.
     *
     * @param msgs List of AgentScope messages
     * @return List of provider-specific request messages
     */
    @Override
    public List<TReq> format(List<Msg> msgs) {
        return TracerRegistry.get().callFormat(this, msgs, () -> doFormat(msgs));
    }

    /**
     * Format AgentScope messages using request-scoped generation options.
     *
     * @param msgs list of AgentScope messages
     * @param options request-scoped generation options; may be {@code null}
     * @return list of provider-specific request messages
     */
    @Override
    public List<TReq> format(List<Msg> msgs, GenerateOptions options) {
        return TracerRegistry.get().callFormat(this, msgs, () -> doFormat(msgs, options));
    }

    protected abstract List<TReq> doFormat(List<Msg> msgs);

    /** Project assistant hints as separate messages for chat protocols that support adjacent turns.
     * Preserve the original message and attach its cache breakpoint only to the final segment.
     */
    protected static List<Msg> splitAssistantHints(List<Msg> messages) {
        List<Msg> projected = null;
        var iterator = messages.listIterator();
        while (iterator.hasNext()) {
            Msg message = iterator.next();
            var blocks = message.getContent();
            if (message.getRole() != MsgRole.ASSISTANT
                    || blocks.size() < 2
                    || !message.hasContentBlocks(HintBlock.class)
                    // Keep tool exchanges atomic for providers requiring adjacent results.
                    || message.hasContentBlocks(ToolUseBlock.class)
                    || message.hasContentBlocks(ToolResultBlock.class)) {
                if (projected != null) projected.add(message);
                continue;
            }
            if (projected == null)
                projected = new ArrayList<>(messages.subList(0, iterator.previousIndex()));
            Msg prefix = withoutCacheBreakpoint(message);
            int start = 0;
            for (int i = 0; i < blocks.size(); i++) {
                if (!(blocks.get(i) instanceof HintBlock)) continue;
                if (i > start) projected.add(prefix.withContent(blocks.subList(start, i)));
                Msg source = i == blocks.size() - 1 ? message : prefix;
                projected.add(source.withContent(List.of(blocks.get(i))));
                start = i + 1;
            }
            if (start < blocks.size())
                projected.add(message.withContent(blocks.subList(start, blocks.size())));
        }
        return projected == null ? messages : projected;
    }

    private static Msg withoutCacheBreakpoint(Msg message) {
        if (!Boolean.TRUE.equals(PromptCacheMetadata.directive(message))) return message;
        var metadata = new HashMap<>(message.getMetadata());
        metadata.put(MessageMetadataKeys.CACHE_CONTROL, false);
        return message.withMetadata(metadata);
    }

    /**
     * Project a batch onto protocols that carry one tool call ID per message. Keep canonical
     * history intact, including assistant messages containing provider-side tool blocks.
     * Protocols supporting a list of results natively need no projection.
     */
    protected static List<Msg> expandToolResults(List<Msg> messages) {
        List<Msg> expanded = null;
        var iterator = messages.listIterator();
        while (iterator.hasNext()) {
            Msg message = iterator.next();
            List<ToolResultBlock> results =
                    message.getRole() == MsgRole.TOOL && message.getContent().size() > 1
                            ? message.getContentBlocks(ToolResultBlock.class)
                            : List.of();
            if (results.size() < 2) {
                if (expanded != null) expanded.add(message);
                continue;
            }
            if (expanded == null) {
                expanded = new ArrayList<>(messages.subList(0, iterator.previousIndex()));
            }
            // Keep the original cache boundary on the last result only.
            Msg prefix = withoutCacheBreakpoint(message);
            for (int i = 0; i < results.size(); i++) {
                Msg source = i == results.size() - 1 ? message : prefix;
                expanded.add(source.withContent(List.of(results.get(i))));
            }
        }
        return expanded == null ? messages : expanded;
    }

    /**
     * Format AgentScope messages using request-scoped generation options.
     *
     * <p>The default implementation delegates to {@link #doFormat(List)} for providers that do not
     * need options during message conversion.
     *
     * @param msgs list of AgentScope messages
     * @param options request-scoped generation options; may be {@code null}
     * @return list of provider-specific request messages
     */
    protected List<TReq> doFormat(List<Msg> msgs, GenerateOptions options) {
        return doFormat(msgs);
    }

    /**
     * Extract text content from a message, filtering out ThinkingBlock.
     *
     * @param msg The message to extract text from
     * @return Concatenated text content (newline-separated)
     */
    protected String extractTextContent(Msg msg) {
        return msg.getContent().stream()
                .flatMap(
                        block -> {
                            if (block instanceof TextBlock tb) {
                                return Stream.of(tb.getText());
                            } else if (block instanceof HintBlock hb) {
                                return Stream.of(hb.getHint());
                            } else if (block instanceof ThinkingBlock) {
                                // IMPORTANT: ThinkingBlock is NOT sent back to LLM APIs
                                // ThinkingBlock is stored in memory but skipped when
                                // formatting messages
                                log.debug(
                                        "Skipping ThinkingBlock when formatting message"
                                                + " for LLM API");
                                return Stream.empty();
                            } else if (block instanceof ToolResultBlock toolResult) {
                                // Extract text from tool result output
                                return toolResult.getOutput().stream()
                                        .filter(output -> output instanceof TextBlock)
                                        .map(output -> ((TextBlock) output).getText());
                            }
                            return Stream.empty();
                        })
                .collect(Collectors.joining("\n"));
    }

    /**
     * Extract text content from a single ContentBlock.
     *
     * @param block The content block
     * @return Text content or empty string
     */
    protected String extractTextContent(ContentBlock block) {
        if (block instanceof TextBlock tb) {
            return tb.getText();
        } else if (block instanceof HintBlock hb) {
            return hb.getHint();
        }
        return "";
    }

    /**
     * Check if a message contains multimodal content (images, audio, video).
     *
     * @param msg The message to check
     * @return true if message contains media content
     */
    protected boolean hasMediaContent(Msg msg) {
        for (ContentBlock block : msg.getContent()) {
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
     * Format role label for conversation history.
     *
     * @param role The message role
     * @return Formatted role label (e.g., "User", "Assistant")
     */
    protected String formatRoleLabel(MsgRole role) {
        return switch (role) {
            case USER -> "User";
            case ASSISTANT -> "Assistant";
            case SYSTEM -> "System";
            case TOOL -> "Tool";
        };
    }

    /**
     * Check if a message should bypass history merging in multiagent formatters.
     * Messages with the {@link MessageMetadataKeys#BYPASS_MULTIAGENT_HISTORY_MERGE} flag set to {@code true}
     * should be kept as separate messages rather than merged into the conversation history.
     *
     * @param msg The message to check
     * @return true if message should bypass history merging
     */
    protected boolean shouldBypassHistory(Msg msg) {
        if (msg.getMetadata() == null) {
            return false;
        }
        Object bypassFlag =
                msg.getMetadata().get(MessageMetadataKeys.BYPASS_MULTIAGENT_HISTORY_MERGE);
        return Boolean.TRUE.equals(bypassFlag);
    }

    /**
     * Get an option value from options or fall back to defaultOptions.
     *
     * @param <T>            The type of the option value
     * @param options        The primary options object
     * @param defaultOptions The fallback options object
     * @param getter         Function to extract the value from GenerateOptions
     * @return The option value or null if not found in either options object
     */
    protected <T> T getOptionOrDefault(
            GenerateOptions options,
            GenerateOptions defaultOptions,
            Function<GenerateOptions, T> getter) {
        T value = options != null ? getter.apply(options) : null;
        return value != null
                ? value
                : (defaultOptions != null ? getter.apply(defaultOptions) : null);
    }

    /**
     * Convert tool result output to string representation.
     * Handles multimodal content by converting images/audio/video to textual references.
     *
     * @param output The tool result output blocks (can be null or empty)
     * @return String representation (single items directly, multiple with "- " prefix)
     */
    protected String convertToolResultToString(List<ContentBlock> output) {
        if (output == null || output.isEmpty()) {
            return "";
        }

        List<String> textualOutput = new ArrayList<>();

        for (ContentBlock block : output) {
            if (block instanceof TextBlock tb) {
                textualOutput.add(tb.getText());
            } else if (block instanceof ImageBlock ib) {
                String reference = convertMediaBlockToTextReference(ib, "image");
                textualOutput.add(reference);
            } else if (block instanceof AudioBlock ab) {
                String reference = convertMediaBlockToTextReference(ab, "audio");
                textualOutput.add(reference);
            } else if (block instanceof VideoBlock vb) {
                String reference = convertMediaBlockToTextReference(vb, "video");
                textualOutput.add(reference);
            } else if (block instanceof DataBlock db) {
                String reference = convertMediaBlockToTextReference(db, "data");
                textualOutput.add(reference);
            } else if (block instanceof DocumentBlock doc) {
                // A document is described by name and location. Rendering base64 through the
                // temp-file path would hand a remote model a path on the local disk.
                textualOutput.add(DocumentReferenceRenderer.render(doc));
            }
            // Other block types (e.g., ThinkingBlock) are ignored
        }

        // Behavior: single item returns directly, multiple items use "- " prefix
        if (textualOutput.size() == 1) {
            return textualOutput.get(0);
        } else {
            return textualOutput.stream().map(s -> "- " + s).collect(Collectors.joining("\n"));
        }
    }

    /**
     * Convert a media block (image/audio/video/data) to a textual reference.
     *
     * <p>Documents never reach this helper: {@link #convertToolResultToString} renders them as
     * references directly, so no payload is written to a temporary file.
     *
     * @param block     The media block (ImageBlock, AudioBlock, VideoBlock, or DataBlock)
     * @param mediaType The media type string ("image", "audio", "video", or "data")
     * @return Textual reference to the media (URL or temp file path)
     */
    private String convertMediaBlockToTextReference(ContentBlock block, String mediaType) {
        Source source = getSourceFromBlock(block);

        if (source instanceof URLSource urlSource) {
            return String.format(
                    "The returned %s can be found at: %s", mediaType, urlSource.getUrl());
        } else if (source instanceof Base64Source base64Source) {
            // Save to temp file and return path
            try {
                String filePath =
                        saveBase64DataToTempFile(
                                base64Source.getMediaType(), base64Source.getData());
                return String.format("The returned %s can be found at: %s", mediaType, filePath);
            } catch (IOException e) {
                log.error("Failed to save base64 data to temp file", e);
                return String.format("[%s - failed to save file: %s]", mediaType, e.getMessage());
            }
        } else if (source instanceof FileIdSource fileIdSource) {
            return String.format(
                    "The %s is available as a provider file id: %s",
                    mediaType, fileIdSource.getFileId());
        }

        return String.format("[%s - unsupported source type]", mediaType);
    }

    /**
     * Extract source from a media block.
     *
     * @param block The media block
     * @return The source object
     */
    private Source getSourceFromBlock(ContentBlock block) {
        if (block instanceof ImageBlock ib) {
            return ib.getSource();
        } else if (block instanceof AudioBlock ab) {
            return ab.getSource();
        } else if (block instanceof VideoBlock vb) {
            return vb.getSource();
        } else if (block instanceof DataBlock db) {
            return db.getSource();
        }
        throw new IllegalArgumentException("Unsupported block type: " + block.getClass());
    }

    /**
     * Save base64 data to a temporary file.
     *
     * @param mediaType  The MIME type (e.g., "image/png", "audio/wav")
     * @param base64Data The base64-encoded data (without prefix)
     * @return Absolute path to the temporary file
     * @throws IOException If file creation or writing fails
     */
    protected String saveBase64DataToTempFile(String mediaType, String base64Data)
            throws IOException {
        // Extract extension from MIME type (e.g., "image/png" → ".png")
        String extension = "." + (mediaType.contains("/") ? mediaType.split("/")[1] : mediaType);

        // Create temp file with extension
        Path tempFile = Files.createTempFile("agentscope_", extension);

        // Decode base64 data
        byte[] decodedData = Base64.getDecoder().decode(base64Data);

        // Write to file
        Files.write(tempFile, decodedData);

        log.debug("Saved base64 data to temp file: {}", tempFile);

        // Return absolute path
        return tempFile.toAbsolutePath().toString();
    }
}
