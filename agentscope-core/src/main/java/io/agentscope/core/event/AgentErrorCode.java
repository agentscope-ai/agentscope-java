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
package io.agentscope.core.event;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * Stable failure codes carried by {@link AgentErrorEvent}.
 *
 * <p>These classify a run/reply failure terminal for protocol adapters (for example AG-UI {@code
 * RUN_ERROR}) without exposing provider-specific exception hierarchies.
 */
public enum AgentErrorCode {
    TIMEOUT("TIMEOUT"),
    INTERRUPTED("INTERRUPTED"),
    INVALID_INPUT("INVALID_INPUT"),
    MODEL_ERROR("MODEL_ERROR"),
    TOOL_ERROR("TOOL_ERROR"),
    INTERNAL("INTERNAL");

    private final String value;

    AgentErrorCode(String value) {
        this.value = value;
    }

    @JsonValue
    public String getValue() {
        return value;
    }

    @JsonCreator
    public static AgentErrorCode fromValue(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("AgentErrorCode value must not be null");
        }
        for (AgentErrorCode code : values()) {
            if (code.value.equals(raw)) {
                return code;
            }
        }
        throw new IllegalArgumentException("Unknown AgentErrorCode value: " + raw);
    }
}
