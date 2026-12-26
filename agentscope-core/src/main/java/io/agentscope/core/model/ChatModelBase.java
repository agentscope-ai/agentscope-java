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

import io.agentscope.core.credential.ModelCard;
import io.agentscope.core.message.Msg;
import io.agentscope.core.tracing.TracerRegistry;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;

/**
 * Abstract base class for all models in the AgentScope framework.
 *
 * <p>This class provides common functionality for model including basic model invocation and tracing.
 */
public abstract class ChatModelBase implements Model {

    private static final Logger logger = LoggerFactory.getLogger(ChatModelBase.class);

    private int contextWindowSize;
    private String catalogProviderId;
    private ModelCard modelCard;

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

    /**
     * Looks up local metadata for an already-configured model, without calling a provider.
     * Concrete adapters call this after setting the bare model name.
     */
    protected final void configureModelCard(String providerId, String modelName) {
        catalogProviderId = providerId;
        if (modelName == null || modelName.isBlank()) {
            return;
        }
        try {
            modelCard =
                    ModelCatalog.load(
                                    providerId,
                                    Thread.currentThread().getContextClassLoader(),
                                    List.of(),
                                    getClass().getClassLoader())
                            .stream()
                            .filter(card -> modelName.equals(card.modelName()))
                            .findFirst()
                            .orElse(null);
            if (modelCard != null) {
                contextWindowSize = modelCard.contextSize();
            }
        } catch (RuntimeException | LinkageError e) {
            logger.debug("Cannot read model metadata for {}:{}", providerId, modelName, e);
        }
    }

    /** An explicit context window wins; a built-in window is the fallback when no card matched. */
    protected final void configureContextWindow(int explicit, int fallback) {
        setContextWindowSize(
                explicit >= 0 ? explicit : modelCard != null ? modelCard.contextSize() : fallback);
    }

    /**
     * Gives adapters the declared supported input MIME types without mutating shared formatters.
     * Empty means unknown. A per-request model-name override cannot reuse the configured card.
     */
    protected final List<String> modelInputTypes(GenerateOptions options) {
        ModelCard card = matchingCard(options);
        return card == null || card.inputTypes() == null ? List.of() : card.inputTypes();
    }

    /** Returns the catalog's optional default for the adapter's model-level thinking switch. */
    protected final Boolean modelCardThinkingEnabled() {
        Object value = ModelCardParameters.defaultValue(modelCard, "thinking_enable");
        return value instanceof Boolean enable ? enable : null;
    }

    /** Catalog defaults are separate from user-set defaults and are always lowest priority. */
    protected final GenerateOptions modelCardDefaults(GenerateOptions explicit) {
        return modelCardDefaults(explicit, true);
    }

    /** Variant for a model whose thinking budget is only valid when thinking is enabled. */
    protected final GenerateOptions modelCardDefaults(
            GenerateOptions explicit, boolean allowThinkingBudget) {
        return ModelCardParameters.runtimeDefaults(
                matchingCard(explicit), catalogProviderId, explicit, allowThinkingBudget);
    }

    /** Merges the request, the caller's configured options, and lastly the model card's defaults. */
    protected final GenerateOptions mergeModelOptions(
            GenerateOptions request, GenerateOptions configured) {
        GenerateOptions explicit = GenerateOptions.mergeOptions(request, configured);
        return GenerateOptions.mergeOptions(explicit, modelCardDefaults(explicit));
    }

    private ModelCard matchingCard(GenerateOptions options) {
        String name = options != null ? options.getModelName() : null;
        return modelCard != null && (name == null || name.equals(modelCard.modelName()))
                ? modelCard
                : null;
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
                        () -> attachProvenance(doStream(messages, tools, options), options));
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
