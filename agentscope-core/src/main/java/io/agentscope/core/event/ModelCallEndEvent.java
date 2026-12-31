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
import io.agentscope.core.model.ChatUsage;
import java.util.Collections;
import java.util.Map;

/**
 * Emitted when the agent finishes a model (LLM) call.
 *
 * <p>{@code finishReason} and {@code responseMetadata} carry the provider's own termination reason and
 * response metadata for the call — including error codes and detail structures for calls that
 * failed or were filtered (e.g. sensitive-content blocks that arrive as HTTP 200 with an error
 * body), so middleware can distinguish failure shapes instead of checking for empty content
 * (#2641). Both are null/empty when the provider supplied nothing, and legacy payloads without
 * the two fields deserialize unchanged.
 */
public class ModelCallEndEvent extends AgentEvent {

    private final String replyId;
    private final ChatUsage usage;
    private final String finishReason;
    private final Map<String, Object> responseMetadata;

    @JsonCreator
    public ModelCallEndEvent(
            @JsonProperty("id") String id,
            @JsonProperty("createdAt") String createdAt,
            @JsonProperty("replyId") String replyId,
            @JsonProperty("usage") ChatUsage usage,
            @JsonProperty("finish_reason") String finishReason,
            @JsonProperty("response_metadata") Map<String, Object> responseMetadata) {
        super(id, createdAt);
        this.replyId = replyId;
        this.usage = usage;
        this.finishReason = finishReason;
        this.responseMetadata =
                responseMetadata == null || responseMetadata.isEmpty()
                        ? Collections.emptyMap()
                        : Collections.unmodifiableMap(responseMetadata);
    }

    public ModelCallEndEvent(String replyId, ChatUsage usage) {
        this(null, null, replyId, usage, null, null);
    }

    public ModelCallEndEvent(
            String replyId,
            ChatUsage usage,
            String finishReason,
            Map<String, Object> responseMetadata) {
        this(null, null, replyId, usage, finishReason, responseMetadata);
    }

    @Override
    public AgentEventType getType() {
        return AgentEventType.MODEL_CALL_END;
    }

    public String getReplyId() {
        return replyId;
    }

    public ChatUsage getUsage() {
        return usage;
    }

    /** The provider's finish reason for the call, or null when the provider supplied none. */
    @JsonProperty("finish_reason")
    public String getFinishReason() {
        return finishReason;
    }

    /**
     * Provider-specific response metadata for the call (error codes, filter details), never
     * null. Distinct from the envelope metadata on {@link AgentEvent} itself.
     */
    @JsonProperty("response_metadata")
    public Map<String, Object> getResponseMetadata() {
        return responseMetadata;
    }
}
