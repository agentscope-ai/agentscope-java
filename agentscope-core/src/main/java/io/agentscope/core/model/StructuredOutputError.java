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
package io.agentscope.core.model;

import io.agentscope.core.exception.DeveloperOrientedException;

/** A structured response reached its limit and cannot be resumed as free-form text. */
public final class StructuredOutputError extends DeveloperOrientedException {
    /** Creates an error for a structured response truncated by the output limit. */
    public StructuredOutputError() {
        super("Structured output was truncated. Increase the output token budget.");
    }
}
