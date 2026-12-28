/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.agentscope.core.model;

import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.tracing.TracerRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import reactor.core.publisher.Flux;

/**
 * Abstract base class for all models in the AgentScope framework.
 *
 * <p>This class provides common functionality for model including basic model invocation and tracing.
 */
public abstract class ChatModelBase implements Model {

    private int contextWindowSize;

    private Boolean nativeStructuredOutput;

    private Boolean nativeStructuredOutputWithTools;

    private Boolean supportsToolChoiceSpecific;

    @Override
    public int getContextWindowSize() {
        return contextWindowSize;
    }

    protected void setContextWindowSize(int contextWindowSize) {
        this.contextWindowSize = contextWindowSize;
    }

    @Override
    public boolean supportsNativeStructuredOutput() {
        return nativeStructuredOutput != null ? nativeStructuredOutput : false;
    }

    protected void setNativeStructuredOutput(boolean nativeStructuredOutput) {
        this.nativeStructuredOutput = nativeStructuredOutput;
    }

    @Override
    public boolean supportsNativeStructuredOutputWithTools() {
        return nativeStructuredOutputWithTools != null
                ? nativeStructuredOutputWithTools
                : supportsNativeStructuredOutput();
    }

    protected void setNativeStructuredOutputWithTools(boolean nativeStructuredOutputWithTools) {
        this.nativeStructuredOutputWithTools = nativeStructuredOutputWithTools;
    }

    @Override
    public boolean supportsToolChoiceSpecific() {
        return Boolean.TRUE.equals(supportsToolChoiceSpecific);
    }

    protected void setSupportsToolChoiceSpecific(boolean supportsToolChoiceSpecific) {
        this.supportsToolChoiceSpecific = supportsToolChoiceSpecific;
    }

    /**
     * Stream chat completion responses.
     * The model internally handles message formatting using its configured formatter.
     *
     * <p>Tracing data will be captured once telemetry is enabled.
     *
     * @param messages AgentScope messages to send to the model
     * @param tools Optional list of tool schemas (null or empty if no tools)
     * @param options Optional generation options (null to use defaults)
     * @return Flux stream of chat responses
     */
    @Override
    public final Flux<ChatResponse> stream(
            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        return TracerRegistry.get()
                .callModel(
                        this,
                        messages,
                        tools,
                        options,
                        () ->
                                attachProvenance(
                                        streamWithOptions(messages, tools, options), options));
    }

    private Flux<ChatResponse> streamWithOptions(
            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        if (options == null
                || options.getMaxContinuations() == 0
                || (TextContinuation.hasExplicitInput(options)
                        && !TextContinuation.isStructured(options))) {
            return doStream(messages, tools, options);
        }
        return Flux.defer(() -> new TextContinuation(this, messages, tools, options).stream());
    }

    /**
     * Sends one follow-up after a length stop. Providers may use a native prefix,
     * including a different endpoint or request flags, or call super for a generic turn.
     * Return only newly generated frames. Do not re-enter stream or mutate shared options.
     *
     * @param history original conversation, without synthetic continuation turns
     * @param partialText all assistant text generated so far
     * @param tools tools supplied to the original request
     * @param options original generation settings
     * @return a single provider request's delta stream
     */
    protected Flux<ChatResponse> nativePrefix(
            List<Msg> history,
            String partialText,
            List<ToolSchema> tools,
            GenerateOptions options) {
        List<Msg> next = new ArrayList<>(history);
        next.add(new AssistantMessage(partialText));
        next.add(
                new UserMessage(
                        "Continue from where you stopped without repeating the previous text."));
        return doStream(next, tools, options);
    }

    /**
     * Returns the provider transport identifier for response provenance tagging (e.g. {@code
     * "openai"}), or {@code null} when provenance tagging is not enabled for this model.
     *
     * @return provider transport identifier or {@code null}
     */
    protected String getProviderName() {
        return null;
    }

    /**
     * Returns the opaque endpoint fingerprint for response provenance tagging, or {@code null} for
     * the provider's default endpoint.
     *
     * @param options per-call generation options (may be null)
     * @return endpoint fingerprint or {@code null}
     */
    protected String getEndpointFingerprint(GenerateOptions options) {
        return null;
    }

    private Flux<ChatResponse> attachProvenance(
            Flux<ChatResponse> responses, GenerateOptions options) {
        String provider = getProviderName();
        if (provider == null || provider.isBlank()) {
            return responses;
        }
        String overrideModel = options != null ? options.getModelName() : null;
        String effectiveModel =
                overrideModel != null && !overrideModel.isBlank() ? overrideModel : getModelName();
        Map<String, Object> provenance =
                ModelProvenance.provenanceMetadata(
                        provider, effectiveModel, getEndpointFingerprint(options));
        if (provenance.isEmpty()) {
            return responses;
        }
        return responses.map(response -> ModelProvenance.attachMetadata(response, provenance));
    }

    /**
     * Internal implementation for streaming chat completion responses.
     * Subclasses must implement their specific logic here.
     *
     * @param messages AgentScope messages to send to the model
     * @param tools Optional list of tool schemas (null or empty if no tools)
     * @param options Optional generation options (null to use defaults)
     * @return Flux stream of chat responses
     */
    protected abstract Flux<ChatResponse> doStream(
            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options);
}
