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
package io.agentscope.extensions.judge.bailian;

import java.time.Duration;
import java.util.Objects;

/**
 * Retry policy for retryable Bailian decision failures: HTTP 429, HTTP 5xx, retryable transport
 * errors and per-attempt timeouts. Requests are read-only, so retrying them has no side effects
 * beyond provider metering.
 *
 * @param maxRetries retries after the first attempt; {@code 0} disables retries
 * @param initialBackoff first backoff delay; later delays grow exponentially up to 8x this value
 */
public record BailianDecisionRetryPolicy(int maxRetries, Duration initialBackoff) {

    public static BailianDecisionRetryPolicy defaults() {
        return new BailianDecisionRetryPolicy(2, Duration.ofMillis(500));
    }

    public static BailianDecisionRetryPolicy none() {
        return new BailianDecisionRetryPolicy(0, Duration.ofMillis(1));
    }

    public BailianDecisionRetryPolicy {
        Objects.requireNonNull(initialBackoff, "initialBackoff");
        if (maxRetries < 0) {
            throw new IllegalArgumentException("maxRetries must not be negative");
        }
        if (initialBackoff.isZero() || initialBackoff.isNegative()) {
            throw new IllegalArgumentException("initialBackoff must be positive");
        }
    }
}
