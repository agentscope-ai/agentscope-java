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

import reactor.core.publisher.Mono;

/**
 * Pluggable, non-blocking rate and concurrency limiter for {@link Model} invocations.
 *
 * <p>Implementations may enforce local in-memory budgets or delegate to distributed/cluster-wide
 * limiters. Callers acquire a {@link Permit} before invoking the underlying model and must call
 * {@link Permit#release()} when the model stream terminates (completion, error, or cancellation).
 */
@FunctionalInterface
public interface ModelRateLimiter {

    /**
     * Acquires a permit to execute a model request.
     *
     * @param modelName the target model name (may be {@code null})
     * @return a {@link Mono} emitting a {@link Permit} once allowed, or signaling
     *     {@link RateLimitExceededException} when rejected
     */
    Mono<Permit> acquire(String modelName);

    /** Handle representing an acquired request permit. */
    @FunctionalInterface
    interface Permit {

        /** No-op permit for limiters that do not track in-flight concurrency. */
        Permit NOOP = () -> {};

        /** Releases any in-flight concurrency slot held by this permit. Must be idempotent. */
        void release();
    }
}
