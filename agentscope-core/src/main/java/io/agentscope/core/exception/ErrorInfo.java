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

import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serializable;
import java.util.Objects;

/**
 * Immutable, serializable, UI-facing description of a fatal reply error.
 *
 * @param type    stable classification key; defaults to {@link ErrorType#UNKNOWN} when {@code null}
 * @param message short, sanitized, human-readable description (never raw exception text)
 */
public record ErrorInfo(
        @JsonProperty("type") ErrorType type, @JsonProperty("message") String message)
        implements Serializable {

    private static final long serialVersionUID = 1L;

    public ErrorInfo {
        type = type != null ? type : ErrorType.UNKNOWN;
        Objects.requireNonNull(message, "message must not be null");
    }
}
