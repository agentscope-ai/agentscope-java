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
import io.agentscope.core.model.transport.HttpTransportException;
import io.agentscope.core.tool.search.ToolSearchMode;
import java.util.List;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface Model {

    /**
     * Stream chat completion responses.
     * The model internally handles message formatting using its configured formatter.
     *
     * @param messages AgentScope messages to send to the model
     * @param tools Optional list of tool schemas (null or empty if no tools)
     * @param options Optional generation options (null to use defaults)
     * @return Flux stream of chat responses
     */
    Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options);

    /** Generate a typed result directly from the model, using its default execution policy. */
    default <T> Mono<StructuredResponse<T>> generateStructuredOutput(
            List<Msg> messages, Class<T> outputType) {
        return generateStructuredOutput(messages, outputType, null);
    }

    /**
     * Requests a single structured result without running an agent. Tries a named tool when
     * supported, automatic tool selection, a named tool with thinking disabled when available,
     * then a JSON-only prompt. An explicit tool choice bypasses this sequence. A
     * {@link ToolChoice.Specific} supplies the name of the output tool.
     *
     * @param messages non-empty conversation
     * @param outputType target class for the JSON object
     * @param options per-request options, including the execution policy for transient failures
     * @return the validated value and the response from the successful attempt
     * @throws StructuredOutputError via the publisher if the final attempt is truncated
     * @throws StructuredOutputException via the publisher if the final result fails validation
     */
    default <T> Mono<StructuredResponse<T>> generateStructuredOutput(
            List<Msg> messages, Class<T> outputType, GenerateOptions options) {
        return Mono.defer(
                () ->
                        new StructuredOutputGenerator<>(this, messages, outputType, options)
                                .generate());
    }

    /**
     * Whether disabling thinking for this request can change the model's behavior.
     * Providers with per-request control should account for their configured defaults and
     * return false if thinking is already disabled.
     */
    default boolean canDisableThinking(GenerateOptions options) {
        return false;
    }

    /**
     * Returns the bare model name without the provider prefix — the catalog name sent to the
     * upstream API; distinct from the full modelId ({@code providerId:modelName}).
     *
     * @return model name
     */
    String getModelName();

    /**
     * Whether the provider rejected the tool choice for this request. Structured output
     * can then try a different strategy without changing normal stream error handling.
     */
    default boolean isToolChoiceRejected(Throwable error) {
        // Non-streaming providers may wrap an HTTP error. Keep the outer status authoritative.
        if (error instanceof ModelException && !(error instanceof ModelHttpException)) {
            error = error.getCause();
        }
        if (error instanceof ModelHttpException http) {
            return StructuredOutputException.isToolChoiceRejected(
                    http.getStatusCode(), error.getMessage());
        }
        if (error instanceof HttpTransportException transport) {
            return StructuredOutputException.isToolChoiceRejected(
                            transport.getStatusCode(), transport.getMessage())
                    || StructuredOutputException.isToolChoiceRejected(
                            transport.getStatusCode(), transport.getResponseBody());
        }
        return false;
    }

    /**
     * Whether every provider attempt uses the call-scoped {@link ModelRequestObserver}.
     * Implementations opting in must defer all provider effects until the observed publisher is
     * subscribed, including retries and the first invocation of {@link #stream}.
     */
    default boolean observesProviderAttempts() {
        return false;
    }

    /** Native client-side tool loading protocol; ordinary function calling is the default. */
    default ToolSearchMode getToolSearchMode() {
        return ToolSearchMode.FUNCTION;
    }

    /**
     * Whether this model supports native structured output ({@code response_format} with
     * {@code json_schema}). When {@code true}, the agent can pass the output schema directly
     * to the model via {@link GenerateOptions#getResponseFormat()} instead of injecting a
     * synthetic {@code generate_response} tool.
     *
     * @return {@code true} if the model supports native structured output
     * @see #supportsNativeStructuredOutputWithTools()
     */
    default boolean supportsNativeStructuredOutput() {
        return false;
    }

    /**
     * Whether this model correctly handles native structured output ({@code response_format}
     * with {@code json_schema}) when tools are also present in the request.
     *
     * <p>Some OpenAI-compatible providers prioritise the {@code response_format} constraint
     * over tool invocations, causing the model to produce the structured JSON directly and
     * skip tool calling entirely. When this method returns {@code false} and tools are present,
     * the agent falls back to the synthetic {@code generate_response} tool approach, which is
     * fully compatible with the ReAct tool-calling loop.
     *
     * <p>Defaults to {@link #supportsNativeStructuredOutput()}.
     *
     * @return {@code true} if the model handles {@code response_format} alongside tools correctly
     */
    default boolean supportsNativeStructuredOutputWithTools() {
        return supportsNativeStructuredOutput();
    }

    /**
     * Whether this model supports forcing a specific tool call via {@code tool_choice}
     * (i.e. {@link ToolChoice.Specific}).
     *
     * <p>Used by the agent's structured-output fallback path to decide how to force the
     * {@code generate_response} tool when the model fails to call it voluntarily: providers
     * that support {@code ToolChoice.Specific} get a hard {@code tool_choice} constraint,
     * while providers that do not fall back to injecting a prompt reminder message instead.
     *
     * <p>Defaults to {@code false}: unknown and custom models use the prompt-reminder strategy
     * instead of sending a provider-specific constraint they may not support. Models that do
     * support a named tool choice must override this to return {@code true}.
     *
     * @return {@code true} if {@code ToolChoice.Specific} is supported
     */
    default boolean supportsToolChoiceSpecific() {
        return false;
    }

    /** Whether a named tool can be forced with the current request's options. */
    default boolean supportsToolChoiceSpecific(GenerateOptions options) {
        return supportsToolChoiceSpecific();
    }

    /**
     * Returns the model's context window size in tokens, or {@code 0} if unknown.
     *
     * <p>Used by the harness-layer compaction middleware to dynamically compute when to trigger
     * conversation summarization. Implementations should return the total context
     * window (input + output) for the configured model.
     *
     * @return context window size in tokens, or {@code 0} if not available
     */
    default int getContextWindowSize() {
        return 0;
    }
}
