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

import java.time.Instant;
import java.util.Objects;

/** A settled verdict on one attempt, retained in the order in which it was recorded. */
public record VerificationResult(
        boolean passed, String message, String verifier, String createdAt) {

    public VerificationResult(boolean passed, String message, String verifier) {
        this(passed, message, verifier, Instant.now().toString());
    }

    public VerificationResult {
        message = Objects.requireNonNullElse(message, "");
        verifier = Objects.requireNonNullElse(verifier, "");
        Objects.requireNonNull(createdAt, "createdAt");
    }
}
