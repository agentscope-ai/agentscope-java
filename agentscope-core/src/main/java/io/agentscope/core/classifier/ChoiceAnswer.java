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
package io.agentscope.core.classifier;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * A selected alternative with optional provider-reported confidence and probabilities.
 * Missing confidence is {@code null}; an empty map means no distribution was reported.
 * Providers can round differently, so adapters validate the sum without renormalizing the values.
 */
public record ChoiceAnswer(String choice, Double confidence, Map<String, Double> probabilities)
        implements ClassifierAnswer {

    /** Creates an answer and validates any reported confidence and probabilities. */
    public ChoiceAnswer {
        Objects.requireNonNull(choice, "choice");
        if (choice.isBlank()) {
            throw new IllegalArgumentException("choice must not be blank");
        }
        if (confidence != null) {
            checkProbability(confidence);
        }
        probabilities =
                Collections.unmodifiableMap(
                        new LinkedHashMap<>(
                                Objects.requireNonNull(probabilities, "probabilities")));
        probabilities.forEach(
                (name, probability) -> {
                    Objects.requireNonNull(name, "probability name");
                    if (name.isBlank()) {
                        throw new IllegalArgumentException("probability names must not be blank");
                    }
                    checkProbability(Objects.requireNonNull(probability, "probability"));
                });
        if (!probabilities.isEmpty() && !probabilities.containsKey(choice)) {
            throw new IllegalArgumentException("probabilities must include the selected choice");
        }
    }

    /** Creates an answer without reported confidence or probabilities. */
    public ChoiceAnswer(String choice) {
        this(choice, null, Map.of());
    }

    private static void checkProbability(double value) {
        if (!Double.isFinite(value) || value < 0 || value > 1) {
            throw new IllegalArgumentException("confidence and probabilities must be in [0, 1]");
        }
    }
}
