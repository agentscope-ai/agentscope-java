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

import io.agentscope.durable.DurableTypes.LiveEvent;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/** Options for one event stream or subscription. Delta previews are opt-in per connection. */
public final class EventStreamOptions {
    /**
     * Bounded live queue for one stream or subscription. A reconnect replays the per-Thread
     * preview window, which holds up to {@code LocalLiveEvents.RECENT_CHARS} of text, so the queue
     * must be able to hold one complete window instead of truncating a long Step.
     */
    static final int LIVE_BUFFER_CAPACITY = 2048;

    /**
     * Per-poll delivery budget. Draining is bounded independently of the queue size so a large
     * replay cannot monopolize the shared scheduler; callers reschedule immediately while work
     * remains.
     */
    static final int LIVE_DRAIN_BATCH = 128;

    public enum EventDeltaType {
        MESSAGE,
        THINKING,
        TOOL_ARGUMENTS,
        TOOL_OUTPUT,
        TOOL_PROGRESS
    }

    private final String cursor;
    private final boolean fromSnapshot;
    private final Set<EventDeltaType> deltas;

    private EventStreamOptions(Builder builder) {
        if (builder.fromSnapshot && builder.cursor != null)
            throw new IllegalArgumentException("A snapshot start cannot also specify a cursor");
        cursor = builder.cursor;
        fromSnapshot = builder.fromSnapshot;
        deltas = Collections.unmodifiableSet(EnumSet.copyOf(builder.deltas));
    }

    public static Builder builder() {
        return new Builder();
    }

    public static EventStreamOptions defaults() {
        return builder().build();
    }

    public String cursor() {
        return cursor;
    }

    public Set<EventDeltaType> deltas() {
        return deltas;
    }

    boolean accepts(LiveEvent event) {
        return switch (event.type()) {
            case "message.started", "message.delta" -> deltas.contains(EventDeltaType.MESSAGE);
            case "thinking.delta" -> deltas.contains(EventDeltaType.THINKING);
            case "tool.arguments.delta" -> deltas.contains(EventDeltaType.TOOL_ARGUMENTS);
            case "tool.progress.delta" -> deltas.contains(EventDeltaType.TOOL_PROGRESS);
            case "tool.output.delta" -> deltas.contains(EventDeltaType.TOOL_OUTPUT);
            default -> false;
        };
    }

    boolean startsFromSnapshot() {
        return fromSnapshot;
    }

    public static final class Builder {
        private String cursor;
        private boolean fromSnapshot;
        private final EnumSet<EventDeltaType> deltas = EnumSet.noneOf(EventDeltaType.class);

        private Builder() {}

        /** Resume committed event delivery after this Durable cursor. Null starts at history. */
        public Builder after(String value) {
            cursor = value;
            return this;
        }

        /** Start with a consistent snapshot of the requested scope, then follow its cursor. */
        public Builder fromSnapshot() {
            fromSnapshot = true;
            return this;
        }

        /** Enable the selected best-effort previews for this connection. */
        public Builder deltas(EventDeltaType... values) {
            Objects.requireNonNull(values);
            Arrays.stream(values).forEach(value -> deltas.add(Objects.requireNonNull(value)));
            return this;
        }

        public EventStreamOptions build() {
            return new EventStreamOptions(this);
        }
    }
}
