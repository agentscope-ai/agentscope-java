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
package io.agentscope.core.classifier;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Missing measurements are null, distinct from measured zeroes. */
public final class ClassifierUsage {
    private final Long inputTokens;
    private final Long outputTokens;
    private final Duration duration;
    private final Map<String, Object> metadata;

    private ClassifierUsage(Builder builder) {
        if (builder.inputTokens != null && builder.inputTokens < 0) {
            throw new IllegalArgumentException("inputTokens must be non-negative");
        }
        if (builder.outputTokens != null && builder.outputTokens < 0) {
            throw new IllegalArgumentException("outputTokens must be non-negative");
        }
        if (builder.duration != null && builder.duration.isNegative()) {
            throw new IllegalArgumentException("duration must be non-negative");
        }
        inputTokens = builder.inputTokens;
        outputTokens = builder.outputTokens;
        duration = builder.duration;
        metadata = snapshotMetadata(builder.metadata);
    }

    /**
     * Recursively snapshots nested {@link Map} and {@link List} values into unmodifiable copies,
     * preserving iteration order and explicit null values. Map keys and other objects are kept by
     * reference and must not be mutated by callers. Cyclic container values are rejected.
     */
    static Map<String, Object> snapshotMetadata(Map<String, ?> metadata) {
        Objects.requireNonNull(metadata, "metadata");
        var copy = new LinkedHashMap<String, Object>();
        var ancestors = new IdentityHashMap<Object, Boolean>();
        var snapshots = new IdentityHashMap<Object, Object>();
        ancestors.put(metadata, Boolean.TRUE);
        for (var entry : metadata.entrySet()) {
            String key = Objects.requireNonNull(entry.getKey(), "metadata key");
            copy.put(key, snapshotValue(entry.getValue(), ancestors, snapshots));
        }
        return Collections.unmodifiableMap(copy);
    }

    private static Object snapshotValue(
            Object value, Map<Object, Boolean> ancestors, Map<Object, Object> snapshots) {
        if (!(value instanceof Map<?, ?>) && !(value instanceof List<?>)) {
            return value;
        }
        Object snapshot = snapshots.get(value);
        if (snapshot != null) {
            return snapshot;
        }
        if (ancestors.putIfAbsent(value, Boolean.TRUE) != null) {
            throw new IllegalArgumentException("metadata must not contain cyclic containers");
        }
        if (value instanceof Map<?, ?> map) {
            var copy = new LinkedHashMap<Object, Object>();
            for (var entry : map.entrySet()) {
                copy.put(entry.getKey(), snapshotValue(entry.getValue(), ancestors, snapshots));
            }
            snapshot = Collections.unmodifiableMap(copy);
        } else {
            var list = (List<?>) value;
            var copy = new ArrayList<>(list.size());
            for (Object item : list) {
                copy.add(snapshotValue(item, ancestors, snapshots));
            }
            snapshot = Collections.unmodifiableList(copy);
        }
        ancestors.remove(value);
        snapshots.put(value, snapshot);
        return snapshot;
    }

    /** Creates usage with optional token counts and duration. */
    public static ClassifierUsage of(Long inputTokens, Long outputTokens, Duration duration) {
        return builder()
                .inputTokens(inputTokens)
                .outputTokens(outputTokens)
                .duration(duration)
                .build();
    }

    /** Returns a builder with all measurements unset. */
    public static Builder builder() {
        return new Builder();
    }

    /** Returns input tokens, or null if unreported. */
    public Long inputTokens() {
        return inputTokens;
    }

    /** Returns output tokens, or null if unreported. */
    public Long outputTokens() {
        return outputTokens;
    }

    /** Returns the duration, or null if unreported. */
    public Duration duration() {
        return duration;
    }

    /** Returns the unmodifiable provider metadata snapshot, including nested maps and lists. */
    public Map<String, Object> metadata() {
        return metadata;
    }

    /** {@inheritDoc} */
    @Override
    public boolean equals(Object other) {
        return other instanceof ClassifierUsage usage
                && Objects.equals(inputTokens, usage.inputTokens)
                && Objects.equals(outputTokens, usage.outputTokens)
                && Objects.equals(duration, usage.duration)
                && metadata.equals(usage.metadata);
    }

    /** {@inheritDoc} */
    @Override
    public int hashCode() {
        return Objects.hash(inputTokens, outputTokens, duration, metadata);
    }

    /** {@inheritDoc} */
    @Override
    public String toString() {
        return "ClassifierUsage[inputTokens="
                + inputTokens
                + ", outputTokens="
                + outputTokens
                + ", duration="
                + duration
                + ", metadata="
                + metadata
                + "]";
    }

    /** Builds immutable usage snapshots. */
    public static final class Builder {
        private Long inputTokens;
        private Long outputTokens;
        private Duration duration;
        private Map<String, ?> metadata = Map.of();

        private Builder() {}

        /** Sets input tokens, or null if unreported. */
        public Builder inputTokens(Long inputTokens) {
            this.inputTokens = inputTokens;
            return this;
        }

        /** Sets output tokens, or null if unreported. */
        public Builder outputTokens(Long outputTokens) {
            this.outputTokens = outputTokens;
            return this;
        }

        /** Sets the duration, or null if unreported. */
        public Builder duration(Duration duration) {
            this.duration = duration;
            return this;
        }

        /**
         * Sets provider-specific usage metadata. Nested maps and lists are snapshotted on build;
         * other mutable values are kept by reference and must not be mutated afterwards.
         */
        public Builder metadata(Map<String, ?> metadata) {
            this.metadata = metadata;
            return this;
        }

        /** Builds an immutable usage snapshot. */
        public ClassifierUsage build() {
            return new ClassifierUsage(this);
        }
    }
}
