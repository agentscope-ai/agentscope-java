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

/** Per-manager idle capacity, background build limit and maximum checkout wait. */
public record SandboxPrewarmConfig(int size, int maxCreating, Duration acquireTimeout) {
    public SandboxPrewarmConfig {
        Objects.requireNonNull(acquireTimeout);
        if (size < 0 || maxCreating < 1 || acquireTimeout.isNegative()) {
            throw new IllegalArgumentException("Invalid sandbox prewarm limits");
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Prewarming is disabled unless a positive size is set. */
    public static final class Builder {
        private int size;
        private int maxCreating = 1;
        private Duration acquireTimeout = Duration.ofSeconds(2);

        public Builder size(int size) {
            this.size = size;
            return this;
        }

        public Builder maxCreating(int maxCreating) {
            this.maxCreating = maxCreating;
            return this;
        }

        public Builder acquireTimeout(Duration acquireTimeout) {
            this.acquireTimeout = acquireTimeout;
            return this;
        }

        public SandboxPrewarmConfig build() {
            return new SandboxPrewarmConfig(size, maxCreating, acquireTimeout);
        }
    }
}
