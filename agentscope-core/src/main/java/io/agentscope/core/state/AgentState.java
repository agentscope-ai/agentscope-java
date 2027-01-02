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
package io.agentscope.core.state;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import io.agentscope.core.message.Msg;
import io.agentscope.core.permission.PermissionContextState;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Mutable per-agent runtime state.
 *
 * <p>Carries everything a single agent needs to resume mid-conversation: the conversation buffer,
 * a rolling summary, the per-iteration reply identifier, the permission/tool/task sub-contexts,
 * and a counter for the current reasoning iteration.
 *
 * <p>The {@link #context} list is exposed as a defensive copy via {@link #getContext()} and as a
 * live, mutable handle via {@link #contextMutable()}, mirroring the pattern used by
 * {@link TaskContextState}. Storage layers may swap whole {@link AgentState} instances or mutate the
 * inner collections in place.
 *
 * <p>{@code summary} is modelled as a free-form {@link String}; richer structured forms are left
 * for future iterations once context-compression strategies require them.
 */
@JsonIgnoreProperties("shutdown_applied_input_messages")
@JsonPropertyOrder({
    "session_id",
    "thread_id",
    "user_id",
    "summary",
    "context",
    "reply_id",
    "cur_iter",
    "shutdown_interrupted",
    "shutdown_input_message_ids",
    "shutdown_applied_inputs",
    "permission_context",
    "tool_context",
    "tasks_context",
    "plan_mode_context"
})
public final class AgentState implements State {

    private final String sessionId;
    private final String threadId;
    private final String userId;
    private String summary;
    private final List<Msg> context;
    private String replyId;
    private String returnDirectTurn;

    @JsonProperty("return_direct_turn")
    @com.fasterxml.jackson.annotation.JsonInclude(
            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public String getReturnDirectTurn() {
        return returnDirectTurn;
    }

    public void setReturnDirectTurn(String turnId) {
        returnDirectTurn = turnId;
    }

    private List<Msg> finalAnswerRetry;

    /**
     * The transcript of a final-answer gate retry that is still unresolved: for every vetoed
     * round, the model's rejected draft followed by the gate's feedback. It is execution state,
     * not conversation — appended to each model request while the retry is pending and never
     * part of {@link #context} — but it lives on the state so that a resumed call (a suspended
     * run, a handed-off model call) still knows what was rejected. {@code null} once the
     * certified answer lands, when the call ends — completed, failed, or interrupted by the
     * user; a suspension, a cancel, or a shutdown leaves it — or when a new user message
     * starts a fresh turn. It holds at most the fuse's ten rounds.
     *
     * <p>Its messages are request-only copies, all marked {@link Msg#METADATA_SYNTHETIC} — the
     * model's rejected draft included, by design: the mark is what makes a context builder
     * treat them as request projections rather than as conversation to compact or summarize.
     *
     * @return the pending transcript, oldest round first; {@code null} when none is pending
     */
    @JsonProperty("final_answer_retry")
    @com.fasterxml.jackson.annotation.JsonInclude(
            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public List<Msg> getFinalAnswerRetry() {
        return finalAnswerRetry;
    }

    /**
     * Sets the pending final-answer retry transcript.
     *
     * @param finalAnswerRetry the transcript, or {@code null} when none is pending
     */
    public void setFinalAnswerRetry(List<Msg> finalAnswerRetry) {
        this.finalAnswerRetry = finalAnswerRetry;
    }

    private int curIter;
    private boolean shutdownInterrupted;
    private List<String> shutdownInputMessageIds;
    private List<AppliedInputRef> shutdownAppliedInputs;
    private PermissionContextState permissionContext;
    private final ToolContextState toolContext;
    private final TaskContextState tasksContext;
    private final PlanModeContextState planModeContext;

    private AgentState(Builder builder) {
        this.sessionId = builder.sessionId == null ? newHex() : builder.sessionId;
        this.threadId = builder.threadId;
        if (threadId == null || threadId.isBlank())
            throw new IllegalArgumentException("Thread identity must not be blank");
        this.userId = builder.userId;
        this.summary = builder.summary == null ? "" : builder.summary;
        this.context = new ArrayList<>(builder.context);
        this.replyId = builder.replyId == null ? newHex() : builder.replyId;
        this.curIter = builder.curIter;
        this.shutdownInterrupted = builder.shutdownInterrupted;
        this.shutdownInputMessageIds =
                builder.shutdownInputMessageIds == null
                        ? null
                        : new ArrayList<>(builder.shutdownInputMessageIds);
        setShutdownAppliedInputs(builder.shutdownAppliedInputs);
        this.permissionContext =
                builder.permissionContext == null
                        ? PermissionContextState.builder().build()
                        : builder.permissionContext;
        this.toolContext =
                builder.toolContext == null
                        ? ToolContextState.builder().build()
                        : builder.toolContext;
        this.tasksContext =
                builder.tasksContext == null ? new TaskContextState() : builder.tasksContext;
        this.planModeContext =
                builder.planModeContext == null
                        ? new PlanModeContextState()
                        : builder.planModeContext;
        this.finalAnswerRetry = builder.finalAnswerRetry;
    }

    @JsonCreator
    static AgentState fromJson(
            @JsonProperty("session_id") String sessionId,
            @JsonProperty("thread_id") String threadId,
            @JsonProperty("user_id") String userId,
            @JsonProperty("summary") String summary,
            @JsonProperty("context") List<Msg> context,
            @JsonProperty("reply_id") String replyId,
            @JsonProperty("cur_iter") Integer curIter,
            @JsonProperty("shutdown_interrupted") Boolean shutdownInterrupted,
            @JsonProperty("shutdown_input_message_ids") List<String> shutdownInputMessageIds,
            @JsonProperty("shutdown_applied_inputs") List<AppliedInputRef> shutdownAppliedInputs,
            @JsonProperty("permission_context") PermissionContextState permissionContext,
            @JsonProperty("tool_context") ToolContextState toolContext,
            @JsonProperty("tasks_context") TaskContextState tasksContext,
            @JsonProperty("plan_mode_context") PlanModeContextState planModeContext) {
        // AgentScope 2.0 state predates Thread identity and belongs to the canonical main Thread.
        Builder b = builder().threadId(threadId == null || threadId.isBlank() ? "main" : threadId);
        if (sessionId != null) {
            b.sessionId(sessionId);
        }
        if (userId != null) {
            b.userId(userId);
        }
        if (summary != null) {
            b.summary(summary);
        }
        if (context != null) {
            b.context(context);
        }
        if (replyId != null) {
            b.replyId(replyId);
        }
        if (curIter != null) {
            b.curIter(curIter);
        }
        if (shutdownInterrupted != null) {
            b.shutdownInterrupted(shutdownInterrupted);
        }
        if (shutdownInputMessageIds != null) {
            b.shutdownInputMessageIds(shutdownInputMessageIds);
        }
        b.shutdownAppliedInputs(shutdownAppliedInputs);
        if (permissionContext != null) {
            b.permissionContext(permissionContext);
        }
        if (toolContext != null) {
            b.toolContext(toolContext);
        }
        if (tasksContext != null) {
            b.tasksContext(tasksContext);
        }
        if (planModeContext != null) {
            b.planModeContext(planModeContext);
        }
        return b.build();
    }

    private static String newHex() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    @JsonProperty("session_id")
    public String getSessionId() {
        return sessionId;
    }

    @JsonProperty("thread_id")
    public String getThreadId() {
        return threadId;
    }

    /** Nullable; {@code null} = anonymous / single-tenant context. */
    @JsonProperty("user_id")
    public String getUserId() {
        return userId;
    }

    @JsonProperty("summary")
    public String getSummary() {
        return summary;
    }

    public void setSummary(String summary) {
        this.summary = summary == null ? "" : summary;
    }

    /** Defensive copy of the conversation buffer. */
    @JsonProperty("context")
    public List<Msg> getContext() {
        return Collections.unmodifiableList(new ArrayList<>(context));
    }

    /** Live, mutable handle for components that append/replace messages in place. */
    public List<Msg> contextMutable() {
        return context;
    }

    @JsonProperty("reply_id")
    public String getReplyId() {
        return replyId;
    }

    public void setReplyId(String replyId) {
        this.replyId = replyId == null ? newHex() : replyId;
    }

    @JsonProperty("cur_iter")
    public int getCurIter() {
        return curIter;
    }

    public void setCurIter(int curIter) {
        this.curIter = curIter;
    }

    @JsonProperty("shutdown_interrupted")
    public boolean isShutdownInterrupted() {
        return shutdownInterrupted;
    }

    public void setShutdownInterrupted(boolean shutdownInterrupted) {
        this.shutdownInterrupted = shutdownInterrupted;
    }

    /**
     * IDs of the input messages accepted by the call that was interrupted during shutdown.
     *
     * <p>{@code null} means the IDs were not captured (for example, state persisted by an older
     * AgentScope version). An empty list means the interrupted call had no input messages.
     *
     * <p>Callers retrying the same logical request must reuse the original {@link Msg} IDs;
     * rebuilding messages with new IDs identifies a new request and will not match this checkpoint.
     */
    @JsonProperty("shutdown_input_message_ids")
    public List<String> getShutdownInputMessageIds() {
        return shutdownInputMessageIds == null
                ? null
                : Collections.unmodifiableList(new ArrayList<>(shutdownInputMessageIds));
    }

    public void setShutdownInputMessageIds(List<String> shutdownInputMessageIds) {
        this.shutdownInputMessageIds =
                shutdownInputMessageIds == null ? null : new ArrayList<>(shutdownInputMessageIds);
    }

    /**
     * A reference into the saved context, not another copy of the message. A digest is only
     * needed when a return-direct result was replaced by a placeholder before persistence.
     */
    public record AppliedInputRef(int contextIndex, String messageId, String callbackDigest) {}

    /** References to the input messages applied by the interrupted request. */
    @JsonProperty("shutdown_applied_inputs")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public List<AppliedInputRef> getShutdownAppliedInputs() {
        return shutdownAppliedInputs;
    }

    public void setShutdownAppliedInputs(List<AppliedInputRef> messages) {
        shutdownAppliedInputs = messages == null ? null : List.copyOf(messages);
    }

    @JsonProperty("permission_context")
    public PermissionContextState getPermissionContext() {
        return permissionContext;
    }

    /**
     * Replaces the permission context for this session. Used to change the evaluation mode at
     * runtime (e.g. switching into {@link io.agentscope.core.permission.PermissionMode#BYPASS}).
     * Callers that cache a {@code PermissionEngine} per session must rebuild it after this call.
     *
     * @param permissionContext the new (non-null) permission context
     */
    public void setPermissionContext(PermissionContextState permissionContext) {
        this.permissionContext =
                java.util.Objects.requireNonNull(
                        permissionContext, "permissionContext must not be null");
    }

    @JsonProperty("tool_context")
    public ToolContextState getToolContext() {
        return toolContext;
    }

    @JsonProperty("tasks_context")
    public TaskContextState getTasksContext() {
        return tasksContext;
    }

    @JsonProperty("plan_mode_context")
    public PlanModeContextState getPlanModeContext() {
        return planModeContext;
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * Serialize this state to a pretty-printed JSON string.
     *
     * <p>Intended for external storage stores to persist the entire agent state as a single
     * JSON document (e.g., {@code agent_state.json}).
     */
    public String toJson() {
        return io.agentscope.core.util.JsonUtils.getJsonCodec().toPrettyJson(this);
    }

    /**
     * Deserialize an {@link AgentState} from a JSON string produced by {@link #toJson()}.
     */
    public static AgentState fromJsonString(String json) {
        return io.agentscope.core.util.JsonUtils.getJsonCodec().fromJson(json, AgentState.class);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof AgentState other)) {
            return false;
        }
        return curIter == other.curIter
                && shutdownInterrupted == other.shutdownInterrupted
                && Objects.equals(shutdownInputMessageIds, other.shutdownInputMessageIds)
                && Objects.equals(shutdownAppliedInputs, other.shutdownAppliedInputs)
                && Objects.equals(sessionId, other.sessionId)
                && Objects.equals(threadId, other.threadId)
                && Objects.equals(userId, other.userId)
                && Objects.equals(summary, other.summary)
                && Objects.equals(context, other.context)
                && Objects.equals(replyId, other.replyId)
                && Objects.equals(permissionContext, other.permissionContext)
                && Objects.equals(toolContext, other.toolContext)
                && Objects.equals(tasksContext, other.tasksContext)
                && Objects.equals(planModeContext, other.planModeContext)
                && Objects.equals(finalAnswerRetry, other.finalAnswerRetry);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                sessionId,
                threadId,
                userId,
                summary,
                context,
                replyId,
                curIter,
                shutdownInterrupted,
                shutdownInputMessageIds,
                shutdownAppliedInputs,
                permissionContext,
                toolContext,
                tasksContext,
                planModeContext,
                finalAnswerRetry);
    }

    @Override
    public String toString() {
        return "AgentState{sessionId="
                + sessionId
                + ", threadId="
                + threadId
                + ", replyId="
                + replyId
                + ", curIter="
                + curIter
                + ", shutdownInterrupted="
                + shutdownInterrupted
                + ", shutdownInputMessageIds="
                + shutdownInputMessageIds
                + ", contextSize="
                + context.size()
                + '}';
    }

    public static final class Builder {
        private String sessionId;
        private String threadId = "main";
        private String userId;
        private String summary;
        private List<Msg> context = new ArrayList<>();
        private String replyId;
        private int curIter;
        private boolean shutdownInterrupted;
        private List<String> shutdownInputMessageIds;
        private List<AppliedInputRef> shutdownAppliedInputs;
        private PermissionContextState permissionContext;
        private ToolContextState toolContext;
        private TaskContextState tasksContext;
        private PlanModeContextState planModeContext;
        private List<Msg> finalAnswerRetry;

        private Builder() {}

        public Builder sessionId(String sessionId) {
            this.sessionId = sessionId;
            return this;
        }

        public Builder threadId(String threadId) {
            this.threadId = threadId;
            return this;
        }

        /** Nullable; {@code null} = anonymous / single-tenant context. */
        public Builder userId(String userId) {
            this.userId = userId;
            return this;
        }

        public Builder summary(String summary) {
            this.summary = summary;
            return this;
        }

        public Builder context(List<Msg> context) {
            this.context = context == null ? new ArrayList<>() : new ArrayList<>(context);
            return this;
        }

        public Builder addMessage(Msg message) {
            Objects.requireNonNull(message, "message must not be null");
            this.context.add(message);
            return this;
        }

        public Builder replyId(String replyId) {
            this.replyId = replyId;
            return this;
        }

        public Builder curIter(int curIter) {
            this.curIter = curIter;
            return this;
        }

        public Builder shutdownInterrupted(boolean shutdownInterrupted) {
            this.shutdownInterrupted = shutdownInterrupted;
            return this;
        }

        public Builder shutdownAppliedInputs(List<AppliedInputRef> messages) {
            this.shutdownAppliedInputs = messages == null ? null : List.copyOf(messages);
            return this;
        }

        public Builder shutdownInputMessageIds(List<String> shutdownInputMessageIds) {
            this.shutdownInputMessageIds =
                    shutdownInputMessageIds == null
                            ? null
                            : new ArrayList<>(shutdownInputMessageIds);
            return this;
        }

        public Builder permissionContext(PermissionContextState permissionContext) {
            this.permissionContext = permissionContext;
            return this;
        }

        public Builder toolContext(ToolContextState toolContext) {
            this.toolContext = toolContext;
            return this;
        }

        public Builder tasksContext(TaskContextState tasksContext) {
            this.tasksContext = tasksContext;
            return this;
        }

        public Builder planModeContext(PlanModeContextState planModeContext) {
            this.planModeContext = planModeContext;
            return this;
        }

        /**
         * Carries a pending final-answer retry transcript, as when a state is copied field by
         * field; {@code null} leaves none pending.
         *
         * @param finalAnswerRetry the transcript, oldest round first, or {@code null}
         * @return this builder
         */
        public Builder finalAnswerRetry(List<Msg> finalAnswerRetry) {
            this.finalAnswerRetry = finalAnswerRetry;
            return this;
        }

        public AgentState build() {
            return new AgentState(this);
        }
    }
}
