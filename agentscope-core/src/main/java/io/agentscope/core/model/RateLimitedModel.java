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

import io.agentscope.core.message.Msg;
import io.agentscope.core.tool.search.ToolSearchMode;
import java.util.List;
import java.util.Objects;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * {@link Model} decorator that enforces proactive rate limiting and/or in-flight concurrency
 * control via a {@link ModelRateLimiter}.
 *
 * <p>Multiple agents sharing either the same {@code RateLimitedModel} instance or the same
 * underlying {@link ModelRateLimiter} share the same request budget.
 */
public final class RateLimitedModel implements Model {

    private final Model delegate;
    private final ModelRateLimiter rateLimiter;

    public RateLimitedModel(Model delegate, ModelRateLimiter rateLimiter) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.rateLimiter = Objects.requireNonNull(rateLimiter, "rateLimiter");
    }

    /** Wraps a model with an in-memory rate limiter built from the given configuration. */
    public static RateLimitedModel wrap(Model delegate, RateLimitConfig config) {
        return new RateLimitedModel(delegate, new InMemoryModelRateLimiter(config));
    }

    /** Wraps a model with a custom or shared {@link ModelRateLimiter}. */
    public static RateLimitedModel wrap(Model delegate, ModelRateLimiter rateLimiter) {
        return new RateLimitedModel(delegate, rateLimiter);
    }

    public Model getDelegate() {
        return delegate;
    }

    public ModelRateLimiter getRateLimiter() {
        return rateLimiter;
    }

    @Override
    public Flux<ChatResponse> stream(
            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        // Release before forwarding terminal signals: retry and thenMany may resubscribe inline.
        return Flux.defer(
                () ->
                        Flux.usingWhen(
                                rateLimiter.acquire(delegate.getModelName()),
                                permit -> delegate.stream(messages, tools, options),
                                permit -> Mono.fromRunnable(permit::release)));
    }

    @Override
    public String getModelName() {
        return delegate.getModelName();
    }

    @Override
    public boolean observesProviderAttempts() {
        return delegate.observesProviderAttempts();
    }

    @Override
    public ToolSearchMode getToolSearchMode() {
        return delegate.getToolSearchMode();
    }

    @Override
    public boolean supportsNativeStructuredOutput() {
        return delegate.supportsNativeStructuredOutput();
    }

    @Override
    public boolean supportsNativeStructuredOutputWithTools() {
        return delegate.supportsNativeStructuredOutputWithTools();
    }

    @Override
    public boolean supportsToolChoiceSpecific() {
        return delegate.supportsToolChoiceSpecific();
    }

    @Override
    public int getContextWindowSize() {
        return delegate.getContextWindowSize();
    }
}
