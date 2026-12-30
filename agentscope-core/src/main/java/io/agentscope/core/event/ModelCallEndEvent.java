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
import io.agentscope.core.model.FinishedReason;

/**
 * Emitted when the agent finishes a model (LLM) call.
 *
 * <p>{@code finishedReason} is the normalized termination reason of the call (for example {@code
 * "completed"}, {@code "length"}, {@code "content_filter"} or {@code "interrupted"}). It is
 * {@code null} only when the event is created without a reason, such as legacy payloads or the
 * fallback-model wrapper.
 */
public class ModelCallEndEvent extends AgentEvent {

    private final String replyId;
    private final ChatUsage usage;
    private final FinishedReason finishedReason;
    private final String finishReason;

    @JsonCreator
    public ModelCallEndEvent(
            @JsonProperty("id") String id,
            @JsonProperty("createdAt") String createdAt,
            @JsonProperty("replyId") String replyId,
            @JsonProperty("usage") ChatUsage usage,
            @JsonProperty("finishedReason") FinishedReason finishedReason,
            @JsonProperty("finishReason") String finishReason) {
        super(id, createdAt);
        this.replyId = replyId;
        this.usage = usage;
        this.finishedReason = finishedReason;
        this.finishReason = finishReason;
    }

    /** Backward-compatible constructor for callers that do not report a finished reason. */
    public ModelCallEndEvent(String id, String createdAt, String replyId, ChatUsage usage) {
        this(id, createdAt, replyId, usage, null, null);
    }

    public ModelCallEndEvent(
            String id, String createdAt, String replyId, ChatUsage usage, FinishedReason reason) {
        this(id, createdAt, replyId, usage, reason, null);
    }

    public ModelCallEndEvent(String replyId, ChatUsage usage) {
        this(replyId, usage, null);
    }

    public ModelCallEndEvent(String replyId, ChatUsage usage, FinishedReason finishedReason) {
        this(replyId, usage, finishedReason, null);
    }

    private ModelCallEndEvent(
            String replyId, ChatUsage usage, FinishedReason finishedReason, String finishReason) {
        this.replyId = replyId;
        this.usage = usage;
        this.finishedReason = finishedReason;
        this.finishReason = finishReason;
    }

    /** Creates an event with a generated event identity and both forms of the finish reason. */
    public static ModelCallEndEvent forCall(
            String replyId, ChatUsage usage, FinishedReason finishedReason, String finishReason) {
        return new ModelCallEndEvent(replyId, usage, finishedReason, finishReason);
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

    /**
     * Returns the normalized termination reason of the model call, or {@code null} when the event
     * was created without one.
     *
     * @return the normalized finished reason, or {@code null}
     */
    @JsonProperty("finishedReason")
    public FinishedReason getFinishedReason() {
        return finishedReason;
    }

    /** Returns the original provider reason, or {@code null} when the provider did not report one. */
    @JsonProperty("finishReason")
    public String getFinishReason() {
        return finishReason;
    }
}
