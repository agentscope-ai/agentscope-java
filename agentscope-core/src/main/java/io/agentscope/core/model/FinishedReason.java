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
package io.agentscope.core.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * Provider-agnostic termination reason of a model response.
 *
 * <p>Raw provider finish strings remain available on {@link ChatResponse#getFinishReason()} for
 * observability; this enum is the normalized view produced by {@link
 * FinishReasons#normalize(String, java.util.Map)} and reported on model-call events.
 */
public enum FinishedReason {

    /** The model finished its response normally. */
    COMPLETED("completed"),

    /** Generation stopped at the provider's output-token limit or context window. */
    LENGTH("length"),

    /** Generation ended at a provider content filter or safety block. */
    CONTENT_FILTER("content_filter"),

    /** The response was interrupted by cancellation before the provider finished. */
    INTERRUPTED("interrupted");

    private final String value;

    FinishedReason(String value) {
        this.value = value;
    }

    /**
     * Returns the lower-case wire value of this reason, matching the upstream representation.
     *
     * @return the wire value
     */
    @JsonValue
    public String getValue() {
        return value;
    }

    /**
     * Resolves a wire value (or enum name) to its constant. Unknown values resolve to {@code null}
     * so a newer producer cannot make an older consumer fail to deserialize the whole event.
     *
     * @param value the wire value or enum name, or {@code null}
     * @return the matching reason, or {@code null} when the value is unknown
     */
    @JsonCreator
    public static FinishedReason fromValue(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        for (FinishedReason reason : values()) {
            if (reason.value.equalsIgnoreCase(value) || reason.name().equalsIgnoreCase(value)) {
                return reason;
            }
        }
        return null;
    }
}
