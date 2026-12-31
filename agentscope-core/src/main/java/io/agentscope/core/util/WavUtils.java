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
package io.agentscope.core.util;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Canonical 44-byte little-endian PCM WAV headers. */
public final class WavUtils {
    private WavUtils() {}

    public static byte[] buildStreamingWavHeader() {
        return buildStreamingWavHeader(24000, 1, 16);
    }

    public static byte[] buildStreamingWavHeader(int sampleRate, int channels, int bits) {
        byte[] header = buildWavHeader(0, sampleRate, channels, bits);
        ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).putInt(4, -1).putInt(40, -1);
        return header;
    }

    public static byte[] buildWavHeader(int pcmBytes) {
        return buildWavHeader(pcmBytes, 24000, 1, 16);
    }

    public static byte[] buildWavHeader(int pcmBytes, int sampleRate, int channels, int bits) {
        if (pcmBytes < 0
                || sampleRate <= 0
                || channels <= 0
                || channels > 65535
                || bits <= 0
                || bits > 65535
                || bits % 8 != 0)
            throw new IllegalArgumentException("Invalid PCM format or length");
        int align = channels * (bits / 8);
        long rate = (long) sampleRate * align;
        if (align > 65535 || rate > 0xffffffffL)
            throw new IllegalArgumentException("PCM rate or alignment exceeds WAV limits");
        return ByteBuffer.allocate(44)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0x46464952)
                .putInt(36 + pcmBytes)
                .putInt(0x45564157)
                .putInt(0x20746d66)
                .putInt(16)
                .putShort((short) 1)
                .putShort((short) channels)
                .putInt(sampleRate)
                .putInt((int) rate)
                .putShort((short) align)
                .putShort((short) bits)
                .putInt(0x61746164)
                .putInt(pcmBytes)
                .array();
    }

    /** Patch only canonical streaming headers in place. Leave ordinary files untouched. */
    public static byte[] finalizeStreamingWav(byte[] wav) {
        if (wav.length < 44) return wav;
        ByteBuffer b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN);
        if (b.getInt(0) == 0x46464952
                && b.getInt(4) == -1
                && b.getInt(8) == 0x45564157
                && b.getInt(12) == 0x20746d66
                && b.getInt(16) == 16
                && b.getInt(36) == 0x61746164
                && b.getInt(40) == -1) {
            b.putInt(4, wav.length - 8).putInt(40, wav.length - 44);
        }
        return wav;
    }
}
