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

import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.DataBlock;
import java.io.ByteArrayOutputStream;
import java.util.Base64;
import java.util.Objects;
import reactor.core.publisher.Flux;
import reactor.core.publisher.SynchronousSink;

/** Shares synthesis framing and batch aggregation across audio providers. */
public abstract class TTSModelBase implements TTSModel {
    private final boolean stream;
    private final String mediaType;

    /** Configures the output mode and the format of the provider's audio bytes. */
    protected TTSModelBase(boolean stream, String mediaType) {
        this.stream = stream;
        this.mediaType = Objects.requireNonNull(mediaType);
    }

    /** A provider audio delta or final event. An empty final event may contain usage. */
    public record Frame(byte[] bytes, boolean last, TTSUsage usage) {}

    /** Emits decoded audio and a final frame when the provider confirms completion. */
    protected abstract Flux<Frame> frames(String text);

    @Override
    public final boolean stream() {
        return stream;
    }

    @Override
    public Flux<TTSResponse> synthesize(String text) {
        return Flux.defer(
                () -> {
                    if (text == null || text.isBlank()) {
                        return Flux.error(
                                new IllegalArgumentException("Synthesis text must not be blank"));
                    }
                    Flux<Frame> source =
                            frames(text)
                                    .concatWith(
                                            Flux.error(
                                                    () ->
                                                            new IllegalStateException(
                                                                    "Incomplete audio stream")))
                                    .takeUntil(Frame::last);
                    return source.handle(new Synthesis()::accept);
                });
    }

    // A provider may report cumulative usage on sentence boundaries before the final frame.
    private final class Synthesis {
        private final ByteArrayOutputStream batch = stream ? null : new ByteArrayOutputStream();
        private boolean received;
        private TTSUsage usage;

        void accept(Frame frame, SynchronousSink<TTSResponse> sink) {
            byte[] bytes = frame.bytes();
            received |= bytes.length > 0;
            if (frame.usage() != null) {
                usage = frame.usage();
            }
            if (frame.last() && !received) {
                sink.error(new IllegalStateException("Provider returned no audio"));
            } else if (stream) {
                if (bytes.length > 0 || frame.last()) {
                    sink.next(response(bytes, frame.last(), frame.last() ? usage : frame.usage()));
                }
            } else {
                batch.writeBytes(bytes);
                if (frame.last()) {
                    sink.next(response(batch.toByteArray(), true, usage));
                }
            }
        }
    }

    private TTSResponse response(byte[] bytes, boolean last, TTSUsage usage) {
        DataBlock audio =
                bytes.length == 0
                        ? null
                        : DataBlock.builder()
                                .source(
                                        new Base64Source(
                                                mediaType,
                                                Base64.getEncoder().encodeToString(bytes)))
                                .build();
        return new TTSResponse(audio, mediaType, last, usage);
    }
}
