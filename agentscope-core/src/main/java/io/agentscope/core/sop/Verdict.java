/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.core.sop;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import java.util.Objects;

/** A verifier's decision on one step submission. */
public record Verdict(
        @JsonProperty(required = true)
                @JsonSetter(nulls = Nulls.FAIL)
                @JsonPropertyDescription("Whether the submission meets the step's requirements.")
                boolean passed,
        @JsonPropertyDescription("If rejected, tell the executor exactly what to fix.")
                String message) {

    public Verdict(boolean passed) {
        this(passed, "");
    }

    public Verdict {
        message = Objects.requireNonNullElse(message, "");
    }
}
