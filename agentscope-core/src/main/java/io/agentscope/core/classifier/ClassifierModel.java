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
package io.agentscope.core.classifier;

import reactor.core.publisher.Mono;

/**
 * Evaluates named questions against a single input, independently of the chat model API.
 *
 * <p>Extensions translate requests and answers at the provider boundary. Implementations should
 * defer provider work until subscription and signal unsupported questions and provider errors via
 * the returned publisher.
 */
@FunctionalInterface
public interface ClassifierModel {

    /**
     * Evaluates the request and, on success, emits exactly one response and completes.
     *
     * <p>If a provider declines an individual question, return a {@link RefusalAnswer} for that
     * name in the response. Do not signal an empty result or an error for an individual refusal.
     * Unsupported questions and failures to execute the request are signaled with
     * {@link Mono#error(Throwable)}.
     *
     * @param request the shared input, named questions, and options
     * @return a publisher for the classification response
     */
    Mono<ClassifierResponse> classify(ClassifierRequest request);
}
