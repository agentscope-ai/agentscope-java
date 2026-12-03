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
package io.agentscope.extensions.model.openai.compat.volcengine;

import io.agentscope.core.formatter.MediaUtils;
import io.agentscope.core.message.AudioBlock;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.Source;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.extensions.model.openai.dto.OpenAIContentPart;
import io.agentscope.extensions.model.openai.dto.OpenAIMessage;
import io.agentscope.extensions.model.openai.formatter.OpenAIChatFormatter;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Ark-specific formatter. Delegates to the generic OpenAI conversion and then applies two
 * add-only deltas: join every {@link ThinkingBlock} on an assistant turn into {@code
 * reasoning_content}, and rebuild audio content parts into {@link ArkInputAudio} (remote URL,
 * base64, or {@code file://} read) with an Ark MIME-to-format map. Non-audio parts are preserved
 * exactly as the generic converter produced them, so other providers and shared classes are
 * untouched.
 */
public class VolcengineFormatter extends OpenAIChatFormatter {

    private static final Logger log = LoggerFactory.getLogger(VolcengineFormatter.class);

    private static final Map<String, String> AUDIO_FORMATS =
            Map.of(
                    "audio/mpeg", "mp3",
                    "audio/mp3", "mp3",
                    "audio/wav", "wav",
                    "audio/aac", "aac",
                    "audio/mp4", "m4a");

    @Override
    protected OpenAIMessage convertMessage(Msg msg, boolean hasMedia) {
        OpenAIMessage result = super.convertMessage(msg, hasMedia);
        if (result == null) {
            return null;
        }

        if (msg.getRole() == MsgRole.ASSISTANT) {
            String joined =
                    msg.getContentBlocks(ThinkingBlock.class).stream()
                            .map(ThinkingBlock::getThinking)
                            .filter(s -> s != null && !s.isEmpty())
                            .collect(Collectors.joining("\n"));
            if (!joined.isEmpty()) {
                result.setReasoningContent(joined);
            }
        }

        List<ContentBlock> audioBlocks = audioBearingBlocks(msg);
        if (audioBlocks != null && result.getContent() instanceof List) {
            List<OpenAIContentPart> parts = result.getContentAsList();
            if (parts != null) {
                result.setContent(replaceAudioParts(audioBlocks, parts));
            }
        }
        return result;
    }

    /** Source blocks whose audio parts need rebuilding, or null when the turn carries no audio. */
    private List<ContentBlock> audioBearingBlocks(Msg msg) {
        List<ContentBlock> blocks;
        if (msg.getRole() == MsgRole.USER) {
            blocks = msg.getContent();
        } else if (msg.getRole() == MsgRole.TOOL) {
            ToolResultBlock result = msg.getFirstContentBlock(ToolResultBlock.class);
            blocks = result != null ? result.getOutput() : null;
        } else {
            return null;
        }
        if (blocks == null || blocks.stream().noneMatch(this::isAudio)) {
            return null;
        }
        return blocks;
    }

    private boolean isAudio(ContentBlock block) {
        if (block instanceof AudioBlock) {
            return true;
        }
        if (block instanceof DataBlock data && data.getSource() != null) {
            String mime = resolveMime(data.getSource());
            return mime != null && mime.toLowerCase(Locale.ROOT).startsWith("audio/");
        }
        return false;
    }

    /**
     * Walk source blocks and the generic parts in lockstep (the generic converter emits one part
     * per block except thinking/tool blocks, which emit none), swapping only audio-derived parts.
     */
    private List<OpenAIContentPart> replaceAudioParts(
            List<ContentBlock> blocks, List<OpenAIContentPart> parts) {
        List<OpenAIContentPart> out = new ArrayList<>();
        int pi = 0;
        for (ContentBlock block : blocks) {
            if (block instanceof ThinkingBlock
                    || block instanceof ToolUseBlock
                    || block instanceof ToolResultBlock) {
                continue;
            }
            if (pi >= parts.size()) {
                break;
            }
            OpenAIContentPart part = parts.get(pi++);
            if (isAudio(block)) {
                OpenAIContentPart ark = buildArkAudioPart(block);
                if (ark != null) {
                    out.add(ark);
                }
            } else {
                out.add(part);
            }
        }
        while (pi < parts.size()) {
            out.add(parts.get(pi++));
        }
        return out;
    }

    private OpenAIContentPart buildArkAudioPart(ContentBlock block) {
        Source source =
                block instanceof AudioBlock audio
                        ? audio.getSource()
                        : ((DataBlock) block).getSource();
        if (source == null) {
            return null;
        }
        String mime = resolveMime(source);
        String format = mime == null ? null : AUDIO_FORMATS.get(mime.toLowerCase(Locale.ROOT));
        if (format == null) {
            log.warn("Unsupported Ark audio MIME '{}'; skipping instead of mislabeling", mime);
            return null;
        }
        ArkInputAudio payload;
        if (source instanceof Base64Source b64) {
            payload = new ArkInputAudio(b64.getData(), format);
        } else if (source instanceof URLSource urlSource) {
            String url = urlSource.getUrl();
            if (url != null && url.startsWith("file:")) {
                try {
                    byte[] bytes = Files.readAllBytes(Paths.get(URI.create(url)));
                    payload = new ArkInputAudio(Base64.getEncoder().encodeToString(bytes), format);
                } catch (IOException | IllegalArgumentException e) {
                    log.warn("Failed to read local Ark audio '{}': {}", url, e.getMessage());
                    return null;
                }
            } else {
                payload = new ArkInputAudio(null, format);
                payload.setUrl(url);
            }
        } else {
            return null;
        }
        OpenAIContentPart part = new OpenAIContentPart();
        part.setType("input_audio");
        part.setInputAudio(payload);
        return part;
    }

    private String resolveMime(Source source) {
        try {
            return MediaUtils.resolveMimeType(source);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
