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

import io.agentscope.core.message.ContentBlock;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.nio.channels.ClosedByInterruptException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.util.retry.Retry;

/**
 * Utility class for common Model operations.
 *
 * <p>This class provides shared functionality used across different Model implementations,
 * including timeout and retry logic for model API calls.
 */
public final class ModelUtils {

    private static final Logger LOG = LoggerFactory.getLogger(ModelUtils.class);

    private ModelUtils() {
        // Utility class - prevent instantiation
    }

    /**
     * Adapts a blocking model operation to a lazy, cancellation-aware publisher.
     *
     * <p>Each subscription runs the callable on the model request scheduler. Cancellation
     * still interrupts the worker, but an interruption caused by cancelling that subscription
     * is not reported as an undeliverable error. Failures of an active subscription and
     * unrelated late failures retain Reactor's normal error handling. No global hooks are changed.
     *
     * <p>A null result completes empty, as with {@link Mono#fromCallable(Callable)}. Callers
     * acquiring closeable resources should register {@code doOnDiscard} to close a result
     * returned after cancellation.
     *
     * @param callable the blocking operation, invoked anew for each subscription/retry
     * @param <T> the result type
     * @return a publisher for the result of the operation
     */
    public static <T> Mono<T> fromBlockingCallable(Callable<T> callable) {
        return fromBlockingCallable(callable, ModelSchedulers.requests());
    }

    /** Runs a blocking model operation on the provider's request or stream scheduler. */
    public static <T> Mono<T> fromBlockingCallable(Callable<T> callable, Scheduler scheduler) {
        Objects.requireNonNull(callable, "callable");
        // Defer preserves the callable's cancellation/discard path instead of subscribeOn's
        // optimized callable subscription, which does not discard late results.
        return Mono.defer(
                        () -> {
                            AtomicBoolean cancelled = new AtomicBoolean();
                            return Mono.<T>fromCallable(
                                            () -> {
                                                try {
                                                    return callable.call();
                                                } catch (Exception error) {
                                                    if (cancelled.get() && isInterruption(error)) {
                                                        return null;
                                                    }
                                                    throw error;
                                                }
                                            })
                                    .doOnCancel(() -> cancelled.set(true));
                        })
                .subscribeOn(scheduler);
    }

    private static boolean isInterruption(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof InterruptedException
                    || cause instanceof ClosedByInterruptException
                    || (cause instanceof InterruptedIOException
                            && !(cause instanceof SocketTimeoutException)
                            && Thread.currentThread().isInterrupted())) {
                return true;
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return false;
    }

    /**
     * Applies timeout and retry configuration to a model response Flux.
     *
     * <p>This method wraps the original Flux with timeout and retry operators based on the
     * configuration in GenerateOptions. Both timeout and retry are optional and only applied if
     * configured.
     *
     * <p><b>Timeout Behavior:</b>
     * <ul>
     *   <li>If requestTimeout is configured, the entire request will fail if it exceeds the
     *       specified duration
     *   <li>Timeout triggers a ModelException with details about the timeout duration
     *   <li>If no timeout is configured, requests can run indefinitely
     * </ul>
     *
     * <p><b>Retry Behavior:</b>
     * <ul>
     *   <li>If RetryConfig is provided, failed requests will be retried with exponential backoff
     *       only while the current subscription has not emitted a response with visible content
     *       blocks
     *   <li>Retries respect the maxAttempts, initialBackoff, and maxBackoff settings
     *   <li>Only errors matching the retryOn predicate will be retried
     *   <li>Each retry is logged with attempt number and failure reason
     * </ul>
     *
     * @param responseFlux the original response Flux to enhance
     * @param options generation options containing timeout and retry config (may be null)
     * @param defaultOptions default options to use if options is null
     * @param modelName the name of the model for error messages and logging
     * @param provider the provider name (e.g., "dashscope", "openai") for error messages
     * @return wrapped Flux with timeout and retry applied
     */
    public static Flux<ChatResponse> applyTimeoutAndRetry(
            Flux<ChatResponse> responseFlux,
            GenerateOptions options,
            GenerateOptions defaultOptions,
            String modelName,
            String provider) {

        // Merge options: per-request options (primary) override default options (fallback)
        GenerateOptions effectiveOptions = GenerateOptions.mergeOptions(options, defaultOptions);

        // Extract execution config
        ExecutionConfig execConfig = effectiveOptions.getExecutionConfig();
        if (execConfig != null) {
            // Apply timeout if configured
            Duration timeout = execConfig.getTimeout();
            if (timeout != null) {
                responseFlux =
                        responseFlux.timeout(
                                timeout,
                                Flux.error(
                                        new ModelException(
                                                "Model request timeout after " + timeout,
                                                new TimeoutException(
                                                        "Model request timeout after " + timeout),
                                                modelName,
                                                provider)));
                LOG.debug("Applied timeout: {} for model: {}", timeout, modelName);
            }
        }

        // Observe each subscription inside retry, including its timeout outcome. A request
        // observer is call-scoped; ordinary model calls retain the original source unchanged.
        final Flux<ChatResponse> timed = responseFlux;
        responseFlux =
                Flux.deferContextual(
                        context ->
                                context.<ModelRequestObserver>getOrEmpty(ModelRequestObserver.class)
                                        .map(
                                                observer ->
                                                        observer.observe(
                                                                timed, modelName, provider))
                                        .orElse(timed));

        if (execConfig != null) {
            // Apply retry if configured (maxAttempts > 1 means retry is enabled)
            Integer maxAttempts = execConfig.getMaxAttempts();
            if (maxAttempts != null && maxAttempts > 1) {
                Duration initialBackoff = execConfig.getInitialBackoff();
                Duration maxBackoff = execConfig.getMaxBackoff();
                Predicate<Throwable> retryOn = execConfig.getRetryOn();

                // Use defaults if not specified
                if (initialBackoff == null) {
                    initialBackoff = Duration.ofSeconds(1);
                }
                if (maxBackoff == null) {
                    maxBackoff = Duration.ofSeconds(10);
                }
                if (retryOn == null) {
                    retryOn = error -> true; // retry all errors by default
                }
                // Lambda captures below require effectively final variables
                final int retryCount = maxAttempts - 1;
                final Duration effectiveInitialBackoff = initialBackoff;
                final Duration effectiveMaxBackoff = maxBackoff;
                final Predicate<Throwable> effectiveRetryOn = retryOn;

                // Retrying is only safe before user-visible content is emitted: resubscribing
                // after partial output would reissue the request and downstream would observe
                // the first partial response followed by the retried one, duplicating content.
                // The visibility flag is created inside defer so every subscription (model
                // call) gets a fresh flag, while it persists across retry attempts of the same
                // call.
                final Flux<ChatResponse> source = responseFlux;
                responseFlux =
                        Flux.deferContextual(
                                context -> {
                                    var observer =
                                            context.<ModelRequestObserver>getOrDefault(
                                                    ModelRequestObserver.class, null);
                                    AtomicBoolean emittedVisibleContent = new AtomicBoolean(false);
                                    return source.doOnNext(
                                                    response -> {
                                                        if (hasVisibleContent(response)) {
                                                            emittedVisibleContent.set(true);
                                                        }
                                                    })
                                            .retryWhen(
                                                    Retry.backoff(
                                                                    retryCount,
                                                                    effectiveInitialBackoff)
                                                            .maxBackoff(effectiveMaxBackoff)
                                                            .jitter(0.5)
                                                            .filter(
                                                                    error -> {
                                                                        if (observer != null
                                                                                && !observer
                                                                                        .retryAllowed(
                                                                                                error))
                                                                            return false;
                                                                        if (emittedVisibleContent
                                                                                .get()) {
                                                                            if (effectiveRetryOn
                                                                                    .test(error)) {
                                                                                LOG.warn(
                                                                                        "Skipping"
                                                                                            + " retry"
                                                                                            + " of retryable"
                                                                                            + " error"
                                                                                            + " because"
                                                                                            + " visible"
                                                                                            + " content"
                                                                                            + " was already"
                                                                                            + " emitted"
                                                                                            + " (retrying"
                                                                                            + " would"
                                                                                            + " duplicate"
                                                                                            + " it):"
                                                                                            + " model={},"
                                                                                            + " error={}",
                                                                                        modelName,
                                                                                        error
                                                                                                .getMessage());
                                                                            }
                                                                            return false;
                                                                        }
                                                                        return effectiveRetryOn
                                                                                .test(error);
                                                                    })
                                                            .doBeforeRetry(
                                                                    signal ->
                                                                            LOG.warn(
                                                                                    "Retrying model"
                                                                                        + " request"
                                                                                        + " (attempt"
                                                                                        + " {}/{})"
                                                                                        + " due to:"
                                                                                        + " {}",
                                                                                    signal
                                                                                                    .totalRetriesInARow()
                                                                                            + 1,
                                                                                    retryCount,
                                                                                    signal.failure()
                                                                                            .getMessage(),
                                                                                    signal
                                                                                            .failure())));
                                });
                LOG.debug(
                        "Applied retry config: maxAttempts={}, initialBackoff={},"
                                + " retryBeforeFirstResponse=true for model: {}",
                        maxAttempts,
                        initialBackoff,
                        modelName);
            }
        }

        return responseFlux;
    }

    /**
     * Whether the response carries user-visible content (text, thinking or tool-call deltas).
     */
    private static boolean hasVisibleContent(ChatResponse response) {
        List<ContentBlock> content = response.getContent();
        return content != null && !content.isEmpty();
    }

    /**
     * Ensures GenerateOptions has MODEL_DEFAULTS for executionConfig applied.
     *
     * <p>This method applies the standard default execution configuration to GenerateOptions:
     * <ul>
     *   <li>If options is null, creates new options with MODEL_DEFAULTS
     *   <li>If options has null executionConfig, merges with MODEL_DEFAULTS
     *   <li>Otherwise returns options unchanged
     * </ul>
     *
     * <p>This is used by model builders to ensure that all models have proper default timeout
     * and retry configuration applied, even when users provide custom GenerateOptions without
     * executionConfig.
     *
     * @param options the original options (may be null)
     * @return options with MODEL_DEFAULTS applied as needed
     */
    public static GenerateOptions ensureDefaultExecutionConfig(GenerateOptions options) {
        if (options == null) {
            // No options provided, use MODEL_DEFAULTS
            return GenerateOptions.builder()
                    .executionConfig(ExecutionConfig.MODEL_DEFAULTS)
                    .build();
        }

        if (options.getExecutionConfig() == null) {
            // Options provided but no executionConfig, merge with MODEL_DEFAULTS
            GenerateOptions withDefaults =
                    GenerateOptions.builder()
                            .executionConfig(ExecutionConfig.MODEL_DEFAULTS)
                            .build();
            return GenerateOptions.mergeOptions(options, withDefaults);
        }

        // executionConfig already present, return as-is
        return options;
    }
}
