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
package io.agentscope.extensions.model.openai;

import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.util.WavUtils;
import io.agentscope.extensions.model.openai.dto.OpenAIResponse;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;

/** One response subscription owns one audio stream, even when later deltas omit the ID. */
final class ChatAudioOutput {
    private String id;
    private boolean started;

    ChatResponse append(OpenAIResponse response, ChatResponse parsed, boolean streaming) {
        var choice = response.getFirstChoice();
        if (parsed == null || choice == null || choice.getEffectiveMessage() == null) return parsed;
        var audio = choice.getEffectiveMessage().getAudio();
        if (audio == null) return parsed;
        if (id == null && audio.id() != null && !audio.id().isBlank()) id = audio.id();
        var blocks = new ArrayList<>(parsed.getContent());
        if (audio.transcript() != null && !audio.transcript().isEmpty())
            blocks.add(TextBlock.builder().text(audio.transcript()).build());
        if (audio.data() != null && !audio.data().isEmpty()) {
            String encoded = audio.data();
            if (!started) {
                if (id == null) id = UUID.randomUUID().toString();
                byte[] pcm = Base64.getDecoder().decode(encoded);
                byte[] header =
                        streaming
                                ? WavUtils.buildStreamingWavHeader()
                                : WavUtils.buildWavHeader(pcm.length);
                byte[] wav = Arrays.copyOf(header, header.length + pcm.length);
                System.arraycopy(pcm, 0, wav, header.length, pcm.length);
                encoded = Base64.getEncoder().encodeToString(wav);
                started = true;
            }
            blocks.add(
                    DataBlock.builder()
                            .id(id)
                            .name("speech.wav")
                            .source(new Base64Source("audio/wav", encoded))
                            .build());
        }
        return ChatResponse.builder()
                .id(parsed.getId())
                .content(blocks)
                .usage(parsed.getUsage())
                .metadata(parsed.getMetadata())
                .finishReason(parsed.getFinishReason())
                .build();
    }
}
