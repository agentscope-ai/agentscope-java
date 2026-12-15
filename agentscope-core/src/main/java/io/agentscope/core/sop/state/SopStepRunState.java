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
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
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

    private SopPhase phase = SopPhase.PENDING;
    private List<Msg> given = List.of();
    private List<ContentBlock> submission;
    private final List<VerificationResult> verifications = new ArrayList<>();

    @JsonAnyGetter
    @JsonAnySetter
    @JsonDeserialize(contentUsing = ExtraFieldReader.class)
    private final Map<String, JsonNode> extraFields = new LinkedHashMap<>();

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

    private Map<String, JsonNode> extraProperties() {
        if (getClass() == SopStepRunState.class) {
            return extraFields;
        }
        // Compare declared subclass properties with their stored, unbound representation.
        return JsonUtils.getJsonCodec().convertValue(this, SopStepRunState.class).extraFields;
    }

    /** Preserve numeric precision until the step type is known, across JSON and document stores. */
    private static final class ExtraFieldReader extends JsonDeserializer<JsonNode> {
        private static final ObjectReader READER =
                new ObjectMapper()
                        .readerFor(JsonNode.class)
                        .with(
                                DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS,
                                DeserializationFeature.USE_BIG_INTEGER_FOR_INTS);

        @Override
        public JsonNode deserialize(JsonParser parser, DeserializationContext context)
                throws IOException {
            // Document stores may supply a Float. Widening it to double changes its JSON value.
            if (parser.hasToken(JsonToken.VALUE_NUMBER_FLOAT)
                    && parser.getNumberType() == JsonParser.NumberType.FLOAT) {
                return context.getNodeFactory().numberNode(new BigDecimal(parser.getText()));
            }
            return READER.readValue(parser);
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
                && verifications.equals(other.verifications)
                && extraProperties().equals(other.extraProperties());
    }

    @Override
    public int hashCode() {
        return Objects.hash(phase, given, submission, verifications, extraProperties());
    }
}
