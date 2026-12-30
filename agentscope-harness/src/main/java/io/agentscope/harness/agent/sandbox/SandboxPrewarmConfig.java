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
package io.agentscope.harness.agent.sandbox;

import java.time.Duration;
import java.util.Objects;

/**
 * Per-manager idle capacity, background build limit and maximum checkout wait.
 *
 * @param size target idle capacity, zero to disable
 * @param maxCreating maximum concurrent background allocations
 * @param acquireTimeout maximum wait for a pending build, zero for immediate fallback
 */
public record SandboxPrewarmConfig(int size, int maxCreating, Duration acquireTimeout) {
    /**
     * Validates the pool limits.
     * @throws IllegalArgumentException if size or timeout is negative or maxCreating is below one
     * @throws NullPointerException if the timeout is null
     */
    public SandboxPrewarmConfig {
        Objects.requireNonNull(acquireTimeout);
        if (size < 0 || maxCreating < 1 || acquireTimeout.isNegative()) {
            throw new IllegalArgumentException("Invalid sandbox prewarm limits");
        }
    }

    /** @return a builder with prewarming disabled */
    public static Builder builder() {
        return new Builder();
    }

    /** Prewarming is disabled unless a positive size is set. */
    public static final class Builder {
        private int size;
        private int maxCreating = 1;
        private Duration acquireTimeout = Duration.ofSeconds(2);

        /**
         * Sets the target number of idle sandboxes, including those being built.
         * @param size idle capacity, zero by default
         * @return this builder
         */
        public Builder size(int size) {
            this.size = size;
            return this;
        }

        /**
         * Limits concurrent background allocations independently of on-demand creation.
         * @param maxCreating positive concurrency limit, one by default
         * @return this builder
         */
        public Builder maxCreating(int maxCreating) {
            this.maxCreating = maxCreating;
            return this;
        }

        /**
         * Limits how long a request waits for a pending allocation before creating its own.
         * @param acquireTimeout nonnegative wait, two seconds by default
         * @return this builder
         */
        public Builder acquireTimeout(Duration acquireTimeout) {
            this.acquireTimeout = acquireTimeout;
            return this;
        }

        /** @return the validated pool configuration */
        public SandboxPrewarmConfig build() {
            return new SandboxPrewarmConfig(size, maxCreating, acquireTimeout);
        }
    }
}
