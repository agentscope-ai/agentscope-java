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
package io.agentscope.core.message;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/** How a logical reply ended, independent of individual model calls and invocation status. */
public enum ReplyFinishedReason {
    /** The agent delivered a complete answer. */
    COMPLETED,
    /** The model output limit cut the final answer short. */
    LENGTH,
    /** The user interrupted the reply. */
    INTERRUPTED,
    /** The agent exhausted its iteration budget. */
    EXCEED_MAX_ITERS,
    /** A fatal error terminated the reply. */
    ERROR;

    /** Returns the stable lowercase wire name. */
    @JsonValue
    public String getValue() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** Reads a reply reason from its wire name. */
    @JsonCreator
    public static ReplyFinishedReason fromValue(String value) {
        return valueOf(value.toUpperCase(Locale.ROOT));
    }

    /** Projects a final result. Pauses and Java-specific stops have no matching reply reason. */
    static ReplyFinishedReason project(GenerateReason reason, boolean outputLimitReached) {
        return switch (reason) {
            case MODEL_STOP -> outputLimitReached ? LENGTH : COMPLETED;
            case STRUCTURED_OUTPUT, TOOL_RETURN_DIRECT -> COMPLETED;
            case MAX_ITERATIONS -> outputLimitReached ? LENGTH : EXCEED_MAX_ITERS;
            case INTERRUPTED -> INTERRUPTED;
            case TOOL_CALLS,
                    TOOL_SUSPENDED,
                    HOST_PAUSED,
                    PERMISSION_ASKING,
                    REASONING_STOP_REQUESTED,
                    ACTING_STOP_REQUESTED,
                    MIDDLEWARE_STOP_REQUESTED,
                    ALL_TOOLS_DENIED ->
                    null;
        };
    }
}
