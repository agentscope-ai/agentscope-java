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
package io.agentscope.durable;

import io.agentscope.durable.DurableTypes.RecoveryPolicy;
import java.util.Objects;

/**
 * Host policies resolved once per claim. An absent model retry policy leaves the native
 * Agent configuration in effect. Null Turn limits are unbounded.
 */
public record DurableSettings(
        RecoveryPolicy recoveryPolicy,
        RecoveryPolicy modelRetry,
        Long maxModelCallsPerTurn,
        Long maxTokensPerTurn) {
    public DurableSettings {
        Objects.requireNonNull(recoveryPolicy);
        if (maxModelCallsPerTurn != null && maxModelCallsPerTurn < 1
                || maxTokensPerTurn != null && maxTokensPerTurn < 1)
            throw new IllegalArgumentException("Turn limits must be positive");
    }

    public static Builder builder() {
        return new Builder();
    }

    public boolean hasModelLimits() {
        return maxModelCallsPerTurn != null || maxTokensPerTurn != null;
    }

    /** Remaining admission budget based on known counts, not a reservation at the provider. */
    public record Remaining(Long modelCalls, Long tokens) {
        public boolean exhausted() {
            return modelCalls != null && modelCalls == 0 || tokens != null && tokens == 0;
        }
    }

    public Remaining remaining(DurableUsage usage) {
        var total = usage.total();
        return new Remaining(
                maxModelCallsPerTurn == null
                        ? null
                        : Math.max(0, maxModelCallsPerTurn - total.calls()),
                maxTokensPerTurn == null
                        ? null
                        : Math.max(0, maxTokensPerTurn - total.knownTokens()));
    }

    public static final class Builder {
        private RecoveryPolicy recovery = RecoveryPolicy.defaults();
        private RecoveryPolicy modelRetry;
        private Long calls;
        private Long tokens;

        private Builder() {}

        /** Retries after a retryable failure of a Durable invocation. */
        public Builder recoveryPolicy(RecoveryPolicy policy) {
            recovery = Objects.requireNonNull(policy);
            return this;
        }

        /** Additional provider attempts within one model call, for adapters supporting retries. */
        public Builder modelRetry(RecoveryPolicy policy) {
            modelRetry = Objects.requireNonNull(policy);
            return this;
        }

        public Builder maxModelCallsPerTurn(long limit) {
            calls = limit;
            return this;
        }

        /** Stop new model calls once recorded input and output tokens reach this threshold. */
        public Builder maxTokensPerTurn(long limit) {
            tokens = limit;
            return this;
        }

        public DurableSettings build() {
            return new DurableSettings(recovery, modelRetry, calls, tokens);
        }
    }
}
