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
package io.agentscope.core.sop.state;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.util.JsonUtils;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Mutable progress of one step in one SOP run. A step may extend this class to keep
 * additional JSON properties across a save and a subsequent load as the base type.
 */
public class SopStepRunState {

    private volatile SopPhase phase = SopPhase.PENDING;
    private List<Msg> given = List.of();
    private List<ContentBlock> submission;
    private volatile PendingReply pendingReply;
    private boolean agentPaused;
    private final List<VerificationResult> verifications = new ArrayList<>();

    @JsonAnyGetter
    @JsonAnySetter
    @JsonDeserialize(contentUsing = ExtraFieldReader.class)
    private final Map<String, Object> extraFields = new LinkedHashMap<>();

    /** The request and session that own a paused attempt, even after a save and reload. */
    public record PendingReply(
            String replyId,
            boolean confirmation,
            String userId,
            String sessionId,
            String threadId) {}

    /** Older snapshots and steps that are not waiting have no pending request. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public PendingReply getPendingReply() {
        return pendingReply;
    }

    public void setPendingReply(PendingReply pendingReply) {
        this.pendingReply = pendingReply;
    }

    /** Resume the active agent without adding a second copy of its instructions. */
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    public boolean isAgentPaused() {
        return agentPaused;
    }

    public void setAgentPaused(boolean agentPaused) {
        this.agentPaused = agentPaused;
    }

    public SopPhase getPhase() {
        return phase;
    }

    public void setPhase(SopPhase phase) {
        this.phase = Objects.requireNonNull(phase, "phase");
    }

    /** Original messages for this attempt, retained while waiting for a follow-up. */
    public List<Msg> getGiven() {
        return given;
    }

    public void setGiven(List<Msg> given) {
        this.given = List.copyOf(given);
    }

    /**
     * A waiting executor has no submission ({@code null}). Even an empty list means the
     * executor has handed off its work and the verifier can resume.
     */
    public List<ContentBlock> getSubmission() {
        return submission;
    }

    public void setSubmission(List<ContentBlock> submission) {
        this.submission = submission == null ? null : List.copyOf(submission);
    }

    /** Settled attempts in chronological order. Pausing a step adds no verdict. */
    public List<VerificationResult> getVerifications() {
        return List.copyOf(verifications);
    }

    public void addVerification(VerificationResult result) {
        verifications.add(Objects.requireNonNull(result, "result"));
    }

    @JsonSetter("verifications")
    private void restoreVerifications(List<VerificationResult> results) {
        results.forEach(this::addVerification);
    }

    private Map<String, Object> extraProperties() {
        if (getClass() == SopStepRunState.class) {
            return extraFields;
        }
        // Compare declared subclass properties with their stored, unbound representation.
        return JsonUtils.getJsonCodec().convertValue(this, SopStepRunState.class).extraFields;
    }

    /**
     * Keep the same values for JSON files and in-memory conversions, including nested fields.
     * List stores need content hashes even for equal-length binary data and precise decimals.
     */
    private static final class ExtraFieldReader extends JsonDeserializer<Object> {
        @Override
        public Object deserialize(JsonParser parser, DeserializationContext context)
                throws IOException {
            return switch (parser.currentToken()) {
                case START_OBJECT -> {
                    Map<String, Object> fields = new LinkedHashMap<>();
                    String name;
                    while ((name = parser.nextFieldName()) != null) {
                        parser.nextToken();
                        fields.put(name, deserialize(parser, context));
                    }
                    yield fields;
                }
                case START_ARRAY -> {
                    List<Object> items = new ArrayList<>();
                    while (parser.nextToken() != JsonToken.END_ARRAY) {
                        items.add(deserialize(parser, context));
                    }
                    yield items;
                }
                case VALUE_EMBEDDED_OBJECT -> {
                    Object value = parser.getEmbeddedObject();
                    yield value instanceof byte[] bytes
                            ? context.getBase64Variant().encode(bytes, false)
                            : value;
                }
                case VALUE_NUMBER_INT -> parser.getBigIntegerValue();
                case VALUE_NUMBER_FLOAT -> {
                    // Jackson writes non-finite values as strings.
                    if (parser.isNaN()) {
                        yield parser.getText();
                    }
                    // Widening a Float to double changes its JSON value.
                    BigDecimal value = new BigDecimal(parser.getText());
                    yield value.scale() == 0 ? value.toBigIntegerExact() : value;
                }
                default -> context.readValue(parser, Object.class);
            };
        }
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        return obj instanceof SopStepRunState other
                && phase == other.phase
                && given.equals(other.given)
                && Objects.equals(submission, other.submission)
                && Objects.equals(pendingReply, other.pendingReply)
                && agentPaused == other.agentPaused
                && verifications.equals(other.verifications)
                && extraProperties().equals(other.extraProperties());
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                phase,
                given,
                submission,
                pendingReply,
                agentPaused,
                verifications,
                extraProperties());
    }
}
