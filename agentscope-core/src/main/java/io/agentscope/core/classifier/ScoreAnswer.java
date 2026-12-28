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
 * A possibly fractional score with optional confidence, level legend and distribution.
 *
 * <p>{@code legend} maps zero-based level indices ({@code 0} for the first {@link
 * ScoreQuestion#levels()} entry) to the provider's original legend text, which may be a bare label
 * or include a description. Core validates non-blank labels, non-negative indices, and matching
 * key sets when both {@code legend} and {@code probabilities} are non-empty. The adapter is
 * responsible for checking that the provider legend semantically matches the requested rubric and
 * for provider-specific probability-sum and score-expectation rules.
 */
public record ScoreAnswer(
        double score,
        Double confidence,
        Map<Integer, String> legend,
        Map<Integer, Double> probabilities)
        implements ClassifierAnswer {
    /** Creates an answer with optional confidence and level distributions. */
    public ScoreAnswer {
        if (!Double.isFinite(score) || score < 0) {
            throw new IllegalArgumentException("score must be finite and non-negative");
        }
        if (confidence != null) {
            checkProbability(confidence);
        }
        legend = snapshot(legend, "legend");
        if (legend.values().stream().anyMatch(String::isBlank)) {
            throw new IllegalArgumentException("legend labels must not be blank");
        }
        probabilities = snapshot(probabilities, "probabilities");
        probabilities.values().forEach(ScoreAnswer::checkProbability);
        if (!legend.isEmpty()
                && !probabilities.isEmpty()
                && !legend.keySet().equals(probabilities.keySet())) {
            throw new IllegalArgumentException(
                    "legend and probabilities must cover the same levels");
        }
    }

    /** Creates an answer without confidence or level distributions. */
    public ScoreAnswer(double score) {
        this(score, null, Map.of(), Map.of());
    }

    private static <T> Map<Integer, T> snapshot(Map<Integer, T> values, String name) {
        var copy = new LinkedHashMap<>(Objects.requireNonNull(values, name));
        copy.forEach(
                (index, value) -> {
                    if (Objects.requireNonNull(index, name + " index") < 0) {
                        throw new IllegalArgumentException(name + " indices must be non-negative");
                    }
                    Objects.requireNonNull(value, name + " value");
                });
        return Collections.unmodifiableMap(copy);
    }

    private static void checkProbability(double value) {
        if (!Double.isFinite(value) || value < 0 || value > 1) {
            throw new IllegalArgumentException("confidence and probabilities must be in [0, 1]");
        }
    }
}
