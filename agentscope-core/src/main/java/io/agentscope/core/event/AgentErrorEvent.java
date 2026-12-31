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
import com.fasterxml.jackson.annotation.JsonProperty;
import io.agentscope.core.model.ModelException;
import io.agentscope.core.util.ExceptionUtils;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * Typed failure terminal for a single agent run/reply.
 *
 * <p>For one logical run/reply the stream emits either {@link AgentEndEvent} (success) or exactly
 * one {@link AgentErrorEvent} (failure), never both. HITL / external-execution waits are not
 * failures and must not emit this event.
 *
 * <p>Payloads are intentionally redacted: no API keys, auth headers, or raw provider bodies.
 */
public class AgentErrorEvent extends AgentEvent {

    private static final int MAX_MESSAGE_LENGTH = 500;

    private static final Pattern SENSITIVE_PATTERN =
            Pattern.compile(
                    "(?i)Bearer\\s+[A-Za-z0-9._\\-+/=]+"
                            + "|(?i)authorization\\s*[=:]\\s*(?:Bearer\\s+)?[^\\s,;\"']+"
                            + "|(?i)(api[_-]?key|password|secret|token)\\s*[=:]\\s*[^\\s,;\"']+"
                            + "|sk-[A-Za-z0-9-]{10,}");

    private final String replyId;
    private final AgentErrorCode code;
    private final String message;
    private final String causeType;

    @JsonCreator
    public AgentErrorEvent(
            @JsonProperty("id") String id,
            @JsonProperty("createdAt") String createdAt,
            @JsonProperty("replyId") String replyId,
            @JsonProperty("code") AgentErrorCode code,
            @JsonProperty("message") String message,
            @JsonProperty("causeType") String causeType) {
        super(id, createdAt);
        this.replyId = replyId;
        this.code = code != null ? code : AgentErrorCode.INTERNAL;
        this.message = sanitizeMessage(message);
        this.causeType = causeType;
    }

    public AgentErrorEvent(String replyId, AgentErrorCode code, String message, String causeType) {
        this.replyId = replyId;
        this.code = code != null ? code : AgentErrorCode.INTERNAL;
        this.message = sanitizeMessage(message);
        this.causeType = causeType;
    }

    /**
     * Build a redacted failure terminal from a throwable.
     *
     * @param replyId correlation id for the in-flight reply; may be {@code null} for very early
     *     failures
     * @param error the failure that terminated the stream
     * @return a new {@link AgentErrorEvent}
     */
    public static AgentErrorEvent from(String replyId, Throwable error) {
        AgentErrorCode code = classify(error);
        String message =
                sanitizeMessage(
                        error != null ? ExceptionUtils.getErrorMessage(error) : "Unknown error");
        String causeType = error != null ? error.getClass().getSimpleName() : null;
        return new AgentErrorEvent(replyId, code, message, causeType);
    }

    @Override
    public AgentEventType getType() {
        return AgentEventType.AGENT_ERROR;
    }

    public String getReplyId() {
        return replyId;
    }

    public AgentErrorCode getCode() {
        return code;
    }

    public String getMessage() {
        return message;
    }

    public String getCauseType() {
        return causeType;
    }

    static AgentErrorCode classify(Throwable error) {
        if (error == null) {
            return AgentErrorCode.INTERNAL;
        }
        if (ExceptionUtils.containsInterruptedException(error)
                || containsType(error, CancellationException.class)) {
            return AgentErrorCode.INTERRUPTED;
        }
        if (containsType(error, TimeoutException.class)) {
            return AgentErrorCode.TIMEOUT;
        }
        if (containsType(error, IllegalArgumentException.class)
                || containsType(error, IllegalStateException.class)) {
            return AgentErrorCode.INVALID_INPUT;
        }
        if (containsType(error, ModelException.class)) {
            return AgentErrorCode.MODEL_ERROR;
        }
        if (isToolError(error)) {
            return AgentErrorCode.TOOL_ERROR;
        }
        return AgentErrorCode.INTERNAL;
    }

    static String sanitizeMessage(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "Unknown error";
        }
        String sanitized = SENSITIVE_PATTERN.matcher(raw).replaceAll("[REDACTED]");
        if (sanitized.length() > MAX_MESSAGE_LENGTH) {
            return sanitized.substring(0, MAX_MESSAGE_LENGTH);
        }
        return sanitized;
    }

    private static boolean isToolError(Throwable error) {
        Throwable current = error;
        while (current != null) {
            Package pkg = current.getClass().getPackage();
            if (pkg != null && pkg.getName().startsWith("io.agentscope.core.tool")) {
                return true;
            }
            String simple = current.getClass().getSimpleName();
            if (simple.contains("Tool") && simple.endsWith("Exception")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static boolean containsType(Throwable error, Class<? extends Throwable> type) {
        Throwable current = error;
        while (current != null) {
            if (type.isInstance(current)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}
