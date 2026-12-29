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
package io.agentscope.durable;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Objects;

/** Typed application data owned by one Thread. Revision zero denotes the initial value. */
public record ThreadState<T>(String name, String version, Class<T> type, T initial) {
    public static <T> ThreadState<T> defineState(
            String name, String version, Class<T> type, T initial) {
        return new ThreadState<>(name, version, type, initial);
    }

    public ThreadState {
        DurableJson.text(name, "state name");
        DurableJson.text(version, "state version");
        Objects.requireNonNull(type);
    }

    public record Value<T>(long revision, T value) {}

    public record Stored(String version, long revision, JsonNode value) {
        public Stored {
            DurableJson.text(version, "state version");
            if (revision < 1) throw new IllegalArgumentException("State revision must be positive");
            value = DurableJson.copy(value);
        }
    }

    public record Write(String name, String version, long expectedRevision, JsonNode value) {
        public Write {
            DurableJson.text(name, "state name");
            DurableJson.text(version, "state version");
            if (expectedRevision < 0) throw new IllegalArgumentException("Negative state revision");
            value = DurableJson.copy(value);
        }
    }

    public Value<T> read(Stored stored) {
        if (stored == null)
            return new Value<>(0, DurableJson.convert(DurableJson.value(initial), type));
        if (!version.equals(stored.version()))
            throw new DurableException(
                    DurableException.Code.INCOMPATIBLE, "State definition changed: " + name);
        return new Value<>(stored.revision(), DurableJson.convert(stored.value(), type));
    }

    public Write write(long expectedRevision, T value) {
        return new Write(name, version, expectedRevision, DurableJson.value(type.cast(value)));
    }
}
