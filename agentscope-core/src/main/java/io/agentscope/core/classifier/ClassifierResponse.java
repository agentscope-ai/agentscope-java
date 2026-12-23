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

/** Answers keyed by the original question names, independent of provider response order. */
public final class ClassifierResponse {

    private final Map<String, ClassifierAnswer> answers;

    /**
     * Creates a response without retaining the request. Every question must have a compatible
     * answer or an explicit {@link RefusalAnswer}; missing and unexpected names are rejected.
     */
    public ClassifierResponse(
            ClassifierRequest request, Map<String, ? extends ClassifierAnswer> answers) {
        Objects.requireNonNull(request, "request");
        this.answers =
                Collections.unmodifiableMap(
                        new LinkedHashMap<>(Objects.requireNonNull(answers, "answers")));
        if (!request.questions().keySet().equals(this.answers.keySet())) {
            throw new IllegalArgumentException("answer names must match the question names");
        }
        for (var entry : request.questions().entrySet()) {
            String name = entry.getKey();
            var answer = Objects.requireNonNull(this.answers.get(name), "answer");
            if (!(answer instanceof RefusalAnswer) && !entry.getValue().accepts(answer)) {
                throw new IllegalArgumentException("invalid answer for question: " + name);
            }
        }
    }

    /** Returns the unmodifiable map of answers keyed by the original names. */
    public Map<String, ClassifierAnswer> answers() {
        return answers;
    }

    /**
     * Retrieves a named answer, including a {@link RefusalAnswer} if the question was declined.
     *
     * @throws IllegalArgumentException if the question name is unknown
     */
    public ClassifierAnswer answer(String name) {
        ClassifierAnswer answer = answers.get(Objects.requireNonNull(name, "name"));
        if (answer == null) {
            throw new IllegalArgumentException("unknown question: " + name);
        }
        return answer;
    }

    /**
     * Retrieves a named answer of the expected type.
     *
     * @throws IllegalArgumentException if the question name is unknown
     * @throws ClassCastException if the answer is of a different type
     */
    public <T extends ClassifierAnswer> T answer(String name, Class<T> type) {
        return Objects.requireNonNull(type, "type").cast(answer(name));
    }
}
