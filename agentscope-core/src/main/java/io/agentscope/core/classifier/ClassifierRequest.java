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
 * Named questions about shared text or JSON state and per-call provider options.
 *
 * <p>Maps are shallow snapshots. Callers must not mutate nested state or option values during
 * classification.
 */
public record ClassifierRequest(
        Input state, Map<String, ? extends ClassifierQuestion> questions, Map<String, ?> options) {

    public ClassifierRequest {
        Objects.requireNonNull(state, "state");
        questions = snapshot(questions);
        if (questions.isEmpty()) {
            throw new IllegalArgumentException("questions must not be empty");
        }
        questions.forEach(
                (name, question) -> {
                    if (name.isBlank()) {
                        throw new IllegalArgumentException("question names must not be blank");
                    }
                    Objects.requireNonNull(question, "question");
                });
        options = snapshot(options);
    }

    public ClassifierRequest(Input state, Map<String, ? extends ClassifierQuestion> questions) {
        this(state, questions, Map.of());
    }

    /** Evidence shared by every question in the request. */
    public sealed interface Input permits Text, Json {}

    /** Plain text, for example the latest user message. */
    public record Text(String value) implements Input {
        public Text {
            Objects.requireNonNull(value, "value");
        }
    }

    /** A JSON object, for example a structured conversation history. */
    public record Json(Map<String, ?> value) implements Input {
        public Json {
            value = snapshot(value);
        }
    }

    private static <T> Map<String, T> snapshot(Map<String, T> source) {
        var copy = new LinkedHashMap<>(source);
        copy.keySet().forEach(key -> Objects.requireNonNull(key, "key"));
        return Collections.unmodifiableMap(copy);
    }
}
