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
package io.agentscope.extensions.hub.skill;

import java.io.Closeable;
import java.io.IOException;
import java.util.Objects;
import reactor.core.publisher.Flux;

/**
 * Streaming skill archive served by a {@link SkillHub}.
 *
 * <p>The archive format is known as soon as response headers arrive, while {@link #stream()} yields
 * the archive payload in chunks without buffering the entire archive in memory. Consuming or
 * cancelling {@link #stream()} closes the underlying transport resource automatically; callers that
 * discard an opened {@link SkillArchive} without subscribing to {@link #stream()} should invoke
 * {@link #close()}.
 */
public final class SkillArchive implements Closeable {

    /** Supported archive wire formats. */
    public enum Format {
        ZIP("zip"),
        TAR("tar"),
        TAR_GZ("tar.gz");

        private final String wireValue;

        Format(String wireValue) {
            this.wireValue = wireValue;
        }

        /** Canonical wire format identifier matching upstream skill hub contracts. */
        public String wireValue() {
            return wireValue;
        }
    }

    private final Format format;
    private final Flux<byte[]> stream;
    private final Closeable resource;

    public SkillArchive(Format format, Flux<byte[]> stream) {
        this(format, stream, null);
    }

    public SkillArchive(Format format, Flux<byte[]> stream, Closeable resource) {
        this.format = Objects.requireNonNull(format, "format must not be null");
        this.stream = Objects.requireNonNull(stream, "stream must not be null");
        this.resource = resource;
    }

    /** Archive container format. */
    public Format format() {
        return format;
    }

    /** Ordered byte chunks of the archive payload. */
    public Flux<byte[]> stream() {
        return stream;
    }

    @Override
    public void close() {
        if (resource != null) {
            try {
                resource.close();
            } catch (IOException ignored) {
                // Best-effort cleanup for unconsumed responses.
            }
        }
    }
}
