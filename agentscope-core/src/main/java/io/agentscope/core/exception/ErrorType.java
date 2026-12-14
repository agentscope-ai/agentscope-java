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
package io.agentscope.core.exception;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * Stable classification of a fatal error that terminated a reply.
 *
 * <p>Not model-specific: the status-derived values apply to any upstream service reached during a
 * reply (chat model, embedding, TTS, MCP, etc.). Frontends and callers should branch or localize
 * on this key rather than parsing raw exception messages.
 */
public enum ErrorType {

    /** 401 — credential missing or invalid. */
    AUTHENTICATION("authentication"),

    /** 403 — authenticated but not permitted for this model or endpoint. */
    PERMISSION("permission"),

    /** 429 — rate limit or quota exceeded. */
    RATE_LIMIT("rate_limit"),

    /** 400 / 404 / 422 / other 4xx — malformed or rejected request. */
    INVALID_REQUEST("invalid_request"),

    /** 5xx — an upstream service returned a server error. */
    UPSTREAM("upstream"),

    /** Network error or timeout with no HTTP status available. */
    CONNECTION("connection"),

    /** Framework defect or developer-oriented internal error. */
    INTERNAL("internal"),

    /** The run failed before the agent replied (e.g. model resolution or initial setup). */
    SETUP("setup"),

    /** Fallback when no more specific classification applies. */
    UNKNOWN("unknown");

    private final String value;

    ErrorType(String value) {
        this.value = value;
    }

    /**
     * Returns the stable lowercase wire value for JSON serialization.
     *
     * @return the lowercase identifier
     */
    @JsonValue
    public String getValue() {
        return value;
    }

    /**
     * Resolves an {@link ErrorType} from its wire value or enum name (case-insensitive).
     *
     * @param raw the incoming string value
     * @return the matching {@link ErrorType}
     * @throws IllegalArgumentException if {@code raw} is {@code null} or unrecognized
     */
    @JsonCreator
    public static ErrorType fromValue(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("ErrorType value must not be null");
        }
        for (ErrorType type : values()) {
            if (type.value.equalsIgnoreCase(raw)) {
                return type;
            }
        }
        throw new IllegalArgumentException("Unknown ErrorType value: " + raw);
    }
}
