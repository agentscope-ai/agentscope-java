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
    private final String model;
    private final ClassifierUsage usage;
    private final Map<String, Object> metadata;

    /**
     * Creates a response without retaining the request. Every question must have a compatible
     * answer or an explicit {@link RefusalAnswer}; missing and unexpected names are rejected.
     */
    public ClassifierResponse(
            ClassifierRequest request, Map<String, ? extends ClassifierAnswer> answers) {
        this(request, answers, null, null, Map.of());
    }

    /** Creates a response with optional model, usage and provider metadata. */
    public ClassifierResponse(
            ClassifierRequest request,
            Map<String, ? extends ClassifierAnswer> answers,
            String model,
            ClassifierUsage usage,
            Map<String, ?> metadata) {
        Objects.requireNonNull(request, "request");
        if (model != null && model.isBlank()) {
            throw new IllegalArgumentException("model must not be blank");
        }
        this.model = model;
        this.usage = usage;
        this.metadata = ClassifierUsage.snapshotMetadata(metadata);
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

    /** Returns the provider model, or null if unreported. */
    public String model() {
        return model;
    }

    /** Returns the usage, or null if unreported. */
    public ClassifierUsage usage() {
        return usage;
    }

    /** Returns the unmodifiable provider metadata snapshot, including nested maps and lists. */
    public Map<String, Object> metadata() {
        return metadata;
    }

    /** {@inheritDoc} */
    @Override
    public String toString() {
        return "ClassifierResponse[answers="
                + answers
                + ", model="
                + model
                + ", usage="
                + usage
                + ", metadata="
                + metadata
                + "]";
    }

    /** Returns a builder for answers matching the request's question names. */
    public static Builder builder(
            ClassifierRequest request, Map<String, ? extends ClassifierAnswer> answers) {
        return new Builder(request, answers);
    }

    /** Builds responses with optional provider metadata. */
    public static final class Builder {
        private final ClassifierRequest request;
        private final Map<String, ? extends ClassifierAnswer> answers;
        private String model;
        private ClassifierUsage usage;
        private Map<String, ?> metadata = Map.of();

        private Builder(
                ClassifierRequest request, Map<String, ? extends ClassifierAnswer> answers) {
            this.request = request;
            this.answers = answers;
        }

        /** Sets the provider model, or null if unreported. */
        public Builder model(String model) {
            this.model = model;
            return this;
        }

        /** Sets the usage, or null if unreported. */
        public Builder usage(ClassifierUsage usage) {
            this.usage = usage;
            return this;
        }

        /** Sets provider-specific response metadata. */
        public Builder metadata(Map<String, ?> metadata) {
            this.metadata = metadata;
            return this;
        }

        /** Builds a response and validates answers against the request. */
        public ClassifierResponse build() {
            return new ClassifierResponse(request, answers, model, usage, metadata);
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
