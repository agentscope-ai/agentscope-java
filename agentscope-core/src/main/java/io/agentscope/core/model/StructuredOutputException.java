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

import java.util.Locale;

/** The model rejected the requested output tool or failed to produce a complete, valid result. */
public final class StructuredOutputException extends ModelException {
    public StructuredOutputException(String message) {
        super(message);
    }

    public StructuredOutputException(String message, Throwable cause) {
        super(message, cause);
    }

    /** Whether an HTTP client error identifies the tool choice as unsupported. */
    public static boolean isToolChoiceRejected(Integer status, String detail) {
        if (status == null || (status != 400 && status != 422) || detail == null) return false;
        String message = detail.toLowerCase(Locale.ROOT);
        return message.contains("tool_choice") || message.contains("tool choice");
    }
}
