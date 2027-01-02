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
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.agentscope.core.exception.ErrorInfo;
import io.agentscope.core.message.ReplyFinishedReason;

/**
 * Emitted when an agent finishes processing an invocation.
 */
public class AgentEndEvent extends AgentEvent {

    private final String replyId;

    private final ReplyFinishedReason finishedReason;
    private final ErrorInfo error;

    public AgentEndEvent(String id, String createdAt, String replyId) {
        this(id, createdAt, replyId, null, null);
    }

    @JsonCreator
    public AgentEndEvent(
            @JsonProperty("id") String id,
            @JsonProperty("createdAt") String createdAt,
            @JsonProperty("replyId") String replyId,
            @JsonProperty("finished_reason") ReplyFinishedReason finishedReason,
            @JsonProperty("error") ErrorInfo error) {
        super(id, createdAt);
        this.replyId = replyId;
        this.finishedReason = finishedReason;
        this.error = finishedReason == ReplyFinishedReason.ERROR ? error : null;
    }

    public AgentEndEvent(String replyId) {
        this(replyId, (ReplyFinishedReason) null, null);
    }

    /** Creates an invocation end with a generated event identity. */
    public static AgentEndEvent forReply(
            String replyId, ReplyFinishedReason reason, ErrorInfo error) {
        return new AgentEndEvent(replyId, reason, error);
    }

    private AgentEndEvent(String replyId, ReplyFinishedReason finishedReason, ErrorInfo error) {
        this.replyId = replyId;
        this.finishedReason = finishedReason;
        this.error = finishedReason == ReplyFinishedReason.ERROR ? error : null;
    }

    @Override
    public AgentEventType getType() {
        return AgentEventType.AGENT_END;
    }

    public String getReplyId() {
        return replyId;
    }

    /** Returns the logical reply reason, or null if no terminal reason was recorded. */
    @JsonProperty("finished_reason")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public ReplyFinishedReason getFinishedReason() {
        return finishedReason;
    }

    /** Returns sanitized details of a fatal reply error, if available. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public ErrorInfo getError() {
        return error;
    }
}
