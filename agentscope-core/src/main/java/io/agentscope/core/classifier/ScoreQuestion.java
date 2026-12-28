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

import java.util.List;
import java.util.Map;
import java.util.Objects;

/** An ordered rubric whose first level has score zero. */
public record ScoreQuestion(String instructions, List<Level> levels) implements ClassifierQuestion {
    /** Creates a rubric, treating blank instructions as missing. */
    public ScoreQuestion {
        if (instructions != null && instructions.isBlank()) {
            instructions = null;
        }
        levels = List.copyOf(Objects.requireNonNull(levels, "levels"));
        if (levels.isEmpty()) {
            throw new IllegalArgumentException("levels must not be empty");
        }
    }

    /** A score level with a required label and optional description. */
    public record Level(String label, String description) {
        /** Creates a level, treating a blank description as missing. */
        public Level {
            if (Objects.requireNonNull(label, "label").isBlank()) {
                throw new IllegalArgumentException("label must not be blank");
            }
            if (description != null && description.isBlank()) {
                description = null;
            }
        }

        /** Creates a level without a description. */
        public Level(String label) {
            this(label, null);
        }
    }

    /** Creates a rubric from labels without descriptions. */
    public static ScoreQuestion ofLabels(String instructions, List<String> labels) {
        Objects.requireNonNull(labels, "labels");
        return new ScoreQuestion(instructions, labels.stream().map(Level::new).toList());
    }

    /**
     * Checks structural compatibility with this rubric: the answer is a {@link ScoreAnswer}, its
     * score is within {@code [0, levels.size() - 1]}, and non-empty legend and probability maps cover
     * exactly the zero-based indices {@code 0..levels.size() - 1}. Key-set consistency between the
     * two maps when both are non-empty is guaranteed by {@link ScoreAnswer}.
     *
     * <p>Legend text is not compared with {@link Level#label()}; adapters must verify that the
     * provider's legend matches this rubric's levels and apply provider-specific probability-sum and
     * score-expectation checks.
     */
    @Override
    public boolean accepts(ClassifierAnswer answer) {
        return answer instanceof ScoreAnswer rating
                && rating.score() <= levels.size() - 1
                && coversLevels(rating.legend())
                && coversLevels(rating.probabilities());
    }

    private boolean coversLevels(Map<Integer, ?> values) {
        return values.isEmpty()
                || (values.size() == levels.size()
                        && values.keySet().stream().allMatch(index -> index < levels.size()));
    }
}
