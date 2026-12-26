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
package io.agentscope.core.agent.accumulator;

import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.util.WavUtils;
import java.io.ByteArrayOutputStream;
import java.util.Base64;

/** One logical block. Audio deltas are independently padded base64 payloads. */
final class DataBlockAccumulator {
    private DataBlock block;
    private ByteArrayOutputStream audio;

    void add(DataBlock next) {
        if (next.getSource() instanceof Base64Source source
                && source.getMediaType().regionMatches(true, 0, "audio/", 0, 6)) {
            if (audio == null
                    || !((Base64Source) block.getSource())
                            .getMediaType()
                            .equalsIgnoreCase(source.getMediaType())) {
                audio = new ByteArrayOutputStream();
                block = next;
            }
            audio.writeBytes(Base64.getDecoder().decode(source.getData()));
        } else {
            audio = null;
            block = next;
        }
    }

    DataBlock build() {
        if (audio == null) return block;
        String mime = ((Base64Source) block.getSource()).getMediaType();
        byte[] bytes = audio.toByteArray();
        if ("audio/wav".equalsIgnoreCase(mime)) WavUtils.finalizeStreamingWav(bytes);
        return DataBlock.builder()
                .id(block.getId())
                .name(block.getName())
                .source(
                        Base64Source.builder()
                                .mediaType(mime)
                                .data(Base64.getEncoder().encodeToString(bytes))
                                .build())
                .build();
    }
}
