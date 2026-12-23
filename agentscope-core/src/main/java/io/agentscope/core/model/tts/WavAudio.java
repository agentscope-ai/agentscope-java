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
package io.agentscope.core.model.tts;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** RIFF encoding for signed 16-bit little-endian mono speech samples. */
public final class WavAudio {
    private WavAudio() {}

    /** Wraps a complete PCM recording in a single WAV header. */
    public static byte[] mono16(byte[] pcm, int rate) {
        if (rate <= 0 || pcm.length == 0 || pcm.length % 2 != 0)
            throw new IllegalArgumentException("Invalid PCM16 recording");
        return ByteBuffer.allocate(Math.addExact(44, pcm.length))
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0x46464952)
                .putInt(36 + pcm.length)
                .putInt(0x45564157)
                .putInt(0x20746d66)
                .putInt(16)
                .putShort((short) 1)
                .putShort((short) 1)
                .putInt(rate)
                .putInt(Math.multiplyExact(rate, 2))
                .putShort((short) 2)
                .putShort((short) 16)
                .putInt(0x61746164)
                .putInt(pcm.length)
                .put(pcm)
                .array();
    }
}
