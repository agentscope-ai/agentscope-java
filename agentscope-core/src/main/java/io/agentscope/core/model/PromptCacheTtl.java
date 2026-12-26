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
import java.util.Locale;

/**
 * Supported cache time-to-live (TTL) tiers for explicit prompt prefix caching.
 *
 * <p>On supported providers (such as Alibaba Cloud Bailian Qwen4 compatible endpoints and
 * Anthropic Messages), cache entries expire after the selected duration unless renewed by a cache
 * hit within the TTL window.
 */
public enum PromptCacheTtl {
    /** Five-minute TTL tier ({@code "5m"}), the default when omitted on supported providers. */
    FIVE_MINUTES("5m"),

    /** One-hour TTL tier ({@code "1h"}) for longer reuse intervals across requests. */
    ONE_HOUR("1h");

    private final String value;

    PromptCacheTtl(String value) {
        this.value = value;
    }

    /**
     * Returns the protocol string representation ({@code "5m"} or {@code "1h"}).
     *
     * @return wire TTL value
     */
    @JsonValue
    public String getValue() {
        return value;
    }

    /**
     * Parses a TTL string or enum constant name (case-insensitive, trimmed).
     *
     * @param value wire value ({@code "5m"}, {@code "1h"}) or enum name
     * @return matching {@link PromptCacheTtl}
     * @throws IllegalArgumentException if {@code value} is null, blank, or unsupported
     */
    @JsonCreator
    public static PromptCacheTtl fromValue(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("PromptCacheTtl must not be null or blank");
        }
        String normalized = value.strip().toLowerCase(Locale.ROOT);
        if ("5m".equals(normalized) || "five_minutes".equals(normalized)) {
            return FIVE_MINUTES;
        }
        if ("1h".equals(normalized) || "one_hour".equals(normalized)) {
            return ONE_HOUR;
        }
        throw new IllegalArgumentException(
                "Unsupported PromptCacheTtl '" + value + "'; supported values are 5m, 1h");
    }
}
