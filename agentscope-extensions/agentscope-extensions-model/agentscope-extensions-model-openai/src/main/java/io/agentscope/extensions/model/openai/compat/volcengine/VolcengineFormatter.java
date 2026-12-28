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
import io.agentscope.core.message.URLSource;
import io.agentscope.extensions.model.openai.dto.OpenAIContentPart;
import io.agentscope.extensions.model.openai.dto.OpenAIMessage;
import io.agentscope.extensions.model.openai.formatter.OpenAIChatFormatter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 为 Ark 转换音频输入和 assistant 推理历史。 */
public class VolcengineFormatter extends OpenAIChatFormatter {

    private static final Logger log = LoggerFactory.getLogger(VolcengineFormatter.class);

    private static final Map<String, String> AUDIO_FORMATS =
            Map.of(
                    "audio/mpeg", "mp3",
                    "audio/mp3", "mp3",
                    "audio/wav", "wav",
                    "audio/aac", "aac",
                    "audio/mp4", "m4a");

    // 保留通用转换器的多媒体路径，用 input_audio 位置匹配替换项。
    private static final AudioBlock AUDIO_PLACEHOLDER =
            new AudioBlock(new Base64Source("audio/wav", "AA=="));

    @Override
    protected OpenAIMessage convertMessage(Msg msg, boolean hasMedia) {
        ToolResultBlock toolResult =
                msg.getRole() == MsgRole.TOOL
                        ? msg.getFirstContentBlock(ToolResultBlock.class)
                        : null;
        List<ContentBlock> blocks =
                toolResult != null
                        ? toolResult.getOutput()
                        : (msg.getRole() == MsgRole.USER ? msg.getContent() : List.of());
        if (blocks.stream().anyMatch(this::isAudio)) {
            return convertAudioMessage(msg, toolResult, blocks, hasMedia);
        }

        OpenAIMessage result = super.convertMessage(msg, hasMedia);
        if (result != null && msg.getRole() == MsgRole.ASSISTANT) {
            List<String> thinking =
                    msg.getContentBlocks(ThinkingBlock.class).stream()
                            .map(ThinkingBlock::getThinking)
                            .toList();
            if (thinking.stream().anyMatch(text -> !text.isEmpty())) {
                result.setReasoningContent(String.join("\n", thinking));
            }
        }
        return result;
    }

    private OpenAIMessage convertAudioMessage(
            Msg msg, ToolResultBlock toolResult, List<ContentBlock> blocks, boolean hasMedia) {
        List<ContentBlock> prepared = new ArrayList<>();
        List<ArkInputAudio> audioInputs = new ArrayList<>();
        for (ContentBlock block : blocks) {
            if (isAudio(block)) {
                prepared.add(AUDIO_PLACEHOLDER);
                audioInputs.add(buildArkAudio(block));
            } else {
                prepared.add(block);
            }
        }

        Msg preparedMsg;
        if (toolResult == null) {
            preparedMsg = msg.withContent(prepared);
        } else {
            List<ContentBlock> toolContent = new ArrayList<>(msg.getContent());
            toolContent.set(
                    toolContent.indexOf(toolResult),
                    new ToolResultBlock(
                            toolResult.getId(),
                            toolResult.getName(),
                            prepared,
                            toolResult.getMetadata(),
                            toolResult.getState(),
                            toolResult.getExecutionDetails()));
            preparedMsg = msg.withContent(toolContent);
        }

        OpenAIMessage result = super.convertMessage(preparedMsg, hasMedia);
        if (!audioInputs.isEmpty()) {
            replaceAudioParts(result, audioInputs.iterator());
        }
        return result;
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

    private void replaceAudioParts(OpenAIMessage result, Iterator<ArkInputAudio> audioInputs) {
        List<OpenAIContentPart> parts = result.getContentAsList();
        Map<String, String> cacheControl = null;
        var iterator = parts.listIterator();
        while (iterator.hasNext()) {
            OpenAIContentPart original = iterator.next();
            if (original.getInputAudio() == null) {
                continue;
            }
            ArkInputAudio audio = audioInputs.next();
            if (audio == null) {
                if (original.getCacheControl() != null) {
                    cacheControl = original.getCacheControl();
                }
                iterator.remove();
            } else {
                original.setInputAudio(audio);
            }
        }
        if (audioInputs.hasNext()) {
            throw new IllegalStateException(
                    "OpenAI formatter did not emit all Ark audio placeholders");
        }
        if (parts.isEmpty()) {
            if (cacheControl == null) {
                result.setContent("");
                return;
            }
            parts.add(OpenAIContentPart.text(""));
        }
        if (cacheControl != null) {
            parts.get(parts.size() - 1).setCacheControl(cacheControl);
        }
    }

    private ArkInputAudio buildArkAudio(ContentBlock block) {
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
        if (source instanceof Base64Source b64) {
            return new ArkInputAudio(b64.getData(), format);
        }
        if (source instanceof URLSource urlSource) {
            String url = urlSource.getUrl();
            if (url.regionMatches(true, 0, "file:", 0, 5)) {
                return new ArkInputAudio(readLocalAudio(url), format);
            }
            ArkInputAudio audio = new ArkInputAudio(null, format);
            audio.setUrl(url);
            return audio;
        }
        return null;
    }

    private String readLocalAudio(String url) {
        URI uri = URI.create(url);
        // 只移除 localhost，保留 Windows UNC 路径的主机名。
        if ("localhost".equalsIgnoreCase(uri.getRawAuthority())) {
            uri = URI.create("file://" + uri.getRawPath());
        }
        try {
            Path path = Path.of(uri);
            if (Files.exists(path) && !Files.isRegularFile(path)) {
                throw new IOException("Local Ark audio is not a regular file: " + path);
            }
            return MediaUtils.fileToBase64(path.toString());
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read local Ark audio", e);
        }
    }

    private String resolveMime(Source source) {
        try {
            return MediaUtils.resolveMimeType(source);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
