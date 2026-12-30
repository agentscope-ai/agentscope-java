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
 * Selects a single named alternative. Each criterion maps a choice to its description, which may
 * be {@code null} for a label without a description.
 */
public record ChoiceQuestion(String instructions, Map<String, String> criteria)
        implements ClassifierQuestion {

    /** Creates a question, treating blank instructions like missing instructions. */
    public ChoiceQuestion {
        if (instructions != null && instructions.isBlank()) {
            instructions = null;
        }
        criteria =
                Collections.unmodifiableMap(
                        new LinkedHashMap<>(Objects.requireNonNull(criteria, "criteria")));
        if (criteria.isEmpty()
                || criteria.keySet().stream()
                        .anyMatch(name -> Objects.requireNonNull(name, "choice name").isBlank())) {
            throw new IllegalArgumentException("criteria must contain non-blank choice names");
        }
    }

    /** {@inheritDoc} */
    @Override
    public boolean accepts(ClassifierAnswer answer) {
        return answer instanceof ChoiceAnswer selection
                && criteria.containsKey(selection.choice())
                && (selection.probabilities().isEmpty()
                        || criteria.keySet().equals(selection.probabilities().keySet()));
    }
}
