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

/**
 * A question about the shared input. Extensions can define additional question and answer pairs
 * without changing core.
 */
public interface ClassifierQuestion {

    /** The instruction to evaluate. Use the question name if it is {@code null} or blank. */
    String instructions();

    /** Whether this answer has the expected type and is valid for this question's criteria. */
    boolean accepts(ClassifierAnswer answer);
}
