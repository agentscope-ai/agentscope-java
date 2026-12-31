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
package io.agentscope.harness.agent.tool.search;

import io.agentscope.core.message.ToolErrorKind;
import java.util.Objects;

/** A web search failure with tool-compatible error metadata. Messages are visible to the model and must omit credentials. */
public class WebSearchException extends RuntimeException {
    private final ToolErrorKind kind;
    private final String scope;
    private final boolean retriable;

    public WebSearchException(ToolErrorKind kind, String scope, boolean retriable, String message) {
        this(kind, scope, retriable, message, null);
    }

    public WebSearchException(
            ToolErrorKind kind, String scope, boolean retriable, String message, Throwable cause) {
        super(message, cause);
        this.kind = Objects.requireNonNull(kind, "kind");
        this.scope = scope;
        this.retriable = retriable;
    }

    public ToolErrorKind getKind() {
        return kind;
    }

    public String getScope() {
        return scope;
    }

    public boolean isRetriable() {
        return retriable;
    }

    public static WebSearchException configurationError(String message) {
        return new WebSearchException(ToolErrorKind.CONFIGURATION_ERROR, null, false, message);
    }

    public static WebSearchException invalidArgument(String scope, String message) {
        return new WebSearchException(ToolErrorKind.INVALID_ARGUMENT, scope, false, message);
    }

    public static WebSearchException rateLimited(String scope, String message) {
        return new WebSearchException(ToolErrorKind.RATE_LIMITED, scope, true, message);
    }

    public static WebSearchException timeout(String scope, String message) {
        return new WebSearchException(ToolErrorKind.TIMEOUT, scope, true, message);
    }

    public static WebSearchException timeout(String scope, String message, Throwable cause) {
        return new WebSearchException(ToolErrorKind.TIMEOUT, scope, true, message, cause);
    }

    public static WebSearchException upstreamError(
            String scope, boolean retriable, String message) {
        return new WebSearchException(ToolErrorKind.UPSTREAM_ERROR, scope, retriable, message);
    }

    public static WebSearchException upstreamError(
            String scope, boolean retriable, String message, Throwable cause) {
        return new WebSearchException(
                ToolErrorKind.UPSTREAM_ERROR, scope, retriable, message, cause);
    }

    public static WebSearchException internalError(String scope, String message, Throwable cause) {
        return new WebSearchException(ToolErrorKind.INTERNAL_ERROR, scope, false, message, cause);
    }
}
