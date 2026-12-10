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

import java.time.Duration;
import java.util.Objects;

/**
 * Configuration for proactive client-side model rate limiting and in-flight concurrency control.
 */
public final class RateLimitConfig {

    /** Behavior when the rate or concurrency budget is currently exhausted. */
    public enum OverflowStrategy {
        /** Asynchronously wait until budget becomes available (bounded by {@code maxWaitTime} if set). */
        WAIT,
        /** Immediately fail with {@link RateLimitExceededException}. */
        FAIL_FAST
    }

    private final Integer maxRequests;
    private final Duration window;
    private final Integer burst;
    private final Integer maxConcurrentRequests;
    private final OverflowStrategy overflowStrategy;
    private final Duration maxWaitTime;

    private RateLimitConfig(Builder builder) {
        this.maxRequests = builder.maxRequests;
        this.window = builder.window;
        this.burst = builder.burst != null ? builder.burst : builder.maxRequests;
        this.maxConcurrentRequests = builder.maxConcurrentRequests;
        this.overflowStrategy = builder.overflowStrategy;
        this.maxWaitTime = builder.maxWaitTime;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Convenience factory for a per-minute request budget with async waiting. */
    public static RateLimitConfig requestsPerMinute(int maxRequestsPerMinute) {
        return builder().maxRequests(maxRequestsPerMinute).window(Duration.ofMinutes(1)).build();
    }

    /** Convenience factory for an in-flight concurrency cap with async waiting. */
    public static RateLimitConfig maxConcurrency(int maxConcurrentRequests) {
        return builder().maxConcurrentRequests(maxConcurrentRequests).build();
    }

    public Integer getMaxRequests() {
        return maxRequests;
    }

    public Duration getWindow() {
        return window;
    }

    public Integer getBurst() {
        return burst;
    }

    public Integer getMaxConcurrentRequests() {
        return maxConcurrentRequests;
    }

    public OverflowStrategy getOverflowStrategy() {
        return overflowStrategy;
    }

    public Duration getMaxWaitTime() {
        return maxWaitTime;
    }

    public static final class Builder {
        private Integer maxRequests;
        private Duration window;
        private Integer burst;
        private Integer maxConcurrentRequests;
        private OverflowStrategy overflowStrategy = OverflowStrategy.WAIT;
        private Duration maxWaitTime;

        public Builder maxRequests(Integer maxRequests) {
            if (maxRequests != null && maxRequests < 1) {
                throw new IllegalArgumentException("maxRequests must be >= 1");
            }
            this.maxRequests = maxRequests;
            return this;
        }

        public Builder window(Duration window) {
            if (window != null && (window.isZero() || window.isNegative())) {
                throw new IllegalArgumentException("window must be positive");
            }
            this.window = window;
            return this;
        }

        public Builder burst(Integer burst) {
            if (burst != null && burst < 1) {
                throw new IllegalArgumentException("burst must be >= 1");
            }
            this.burst = burst;
            return this;
        }

        public Builder maxConcurrentRequests(Integer maxConcurrentRequests) {
            if (maxConcurrentRequests != null && maxConcurrentRequests < 1) {
                throw new IllegalArgumentException("maxConcurrentRequests must be >= 1");
            }
            this.maxConcurrentRequests = maxConcurrentRequests;
            return this;
        }

        public Builder overflowStrategy(OverflowStrategy overflowStrategy) {
            this.overflowStrategy = Objects.requireNonNull(overflowStrategy, "overflowStrategy");
            return this;
        }

        public Builder maxWaitTime(Duration maxWaitTime) {
            if (maxWaitTime != null && maxWaitTime.isNegative()) {
                throw new IllegalArgumentException("maxWaitTime must not be negative");
            }
            this.maxWaitTime = maxWaitTime;
            return this;
        }

        public RateLimitConfig build() {
            if (maxRequests == null && maxConcurrentRequests == null) {
                throw new IllegalArgumentException(
                        "At least one of maxRequests or maxConcurrentRequests must be configured");
            }
            if (maxRequests != null && window == null) {
                throw new IllegalArgumentException("window is required when maxRequests is set");
            }
            if (maxRequests == null && (window != null || burst != null)) {
                throw new IllegalArgumentException(
                        "maxRequests is required when window or burst is set");
            }
            return new RateLimitConfig(this);
        }
    }
}
