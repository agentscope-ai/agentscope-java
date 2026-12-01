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
package io.agentscope.extensions.agentprotocol;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.Map;

/**
 * JSON conversion that never fails the caller.
 *
 * <p>Both directions run on a request or run path where a serialization problem must not turn a
 * task into an error: a tool input that cannot be re-read degrades to its raw text, and a value that
 * cannot be written degrades to {@link String#valueOf}. Losing the structure is recoverable;
 * throwing is not.
 */
final class ProtocolJson {

    private static final ObjectMapper JSON = new ObjectMapper();

    private ProtocolJson() {}

    /** Serialized form of {@code value}, or its {@code toString()} when Jackson cannot handle it. */
    static String toJsonQuiet(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            return String.valueOf(value);
        }
    }

    /**
     * Parsed tool input.
     *
     * <p>A JSON object becomes a map; any other valid JSON is wrapped under {@code raw} so the
     * caller always receives a map, and invalid JSON is returned as {@code {"raw": <text>}}.
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> parseInputQuiet(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Object parsed = JSON.readValue(json, Object.class);
            if (parsed instanceof Map<?, ?> map) {
                Map<String, Object> out = new HashMap<>();
                for (Map.Entry<?, ?> e : map.entrySet()) {
                    if (e.getKey() != null) {
                        out.put(String.valueOf(e.getKey()), e.getValue());
                    }
                }
                return out;
            }
            return Map.of("raw", parsed);
        } catch (JsonProcessingException e) {
            return Map.of("raw", json);
        }
    }
}
