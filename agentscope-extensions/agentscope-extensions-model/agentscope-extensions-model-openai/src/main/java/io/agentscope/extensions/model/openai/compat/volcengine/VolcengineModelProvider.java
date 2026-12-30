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
package io.agentscope.extensions.model.openai.compat.volcengine;

import static io.agentscope.core.model.ModelProviderSupport.firstNonBlank;
import static io.agentscope.core.model.ModelProviderSupport.trimToNull;
import static io.agentscope.extensions.model.openai.OpenAIModelProviderSupport.applyAdvancedOptions;

import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelCreationContext;
import io.agentscope.core.model.spi.ModelProvider;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import java.util.Map;

/** Volcengine Ark provider registered through {@link java.util.ServiceLoader}. */
public final class VolcengineModelProvider implements ModelProvider {

    private static final String PREFIX = "volcengine:";
    public static final String DEFAULT_BASE_URL = "https://ark.cn-beijing.volces.com/api/v3";

    @Override
    public String providerId() {
        return "volcengine";
    }

    @Override
    public boolean supports(String modelId) {
        return modelId != null
                && modelId.startsWith(PREFIX)
                && !modelId.substring(PREFIX.length()).isBlank();
    }

    @Override
    public Model create(String modelId) {
        return create(modelId, ModelCreationContext.empty());
    }

    @Override
    public Model create(String modelId, ModelCreationContext context) {
        if (!supports(modelId)) {
            throw new IllegalArgumentException("Unsupported Volcengine model id: " + modelId);
        }

        String apiKey = firstNonBlank(context.getApiKey(), System.getenv("VOLCENGINE_API_KEY"));
        if (apiKey == null) {
            throw new IllegalStateException(
                    "Environment variable VOLCENGINE_API_KEY is required to auto-create model: "
                            + modelId);
        }
        String modelName = modelId.substring(PREFIX.length()).strip();
        String baseUrl = firstNonBlank(context.getBaseUrl(), DEFAULT_BASE_URL);
        String endpointPath = trimToNull(context.getEndpointPath());
        boolean stream = context.getStream() != null ? context.getStream() : true;

        // Ark native json_schema / named tool_choice support is not verified by any default-running
        // regression, so default to the agent fallback strategies; callers opt in via context.
        OpenAIChatModel.Builder builder =
                OpenAIChatModel.builder().apiKey(apiKey).modelName(modelName).stream(stream)
                        .baseUrl(baseUrl)
                        .endpointPath(endpointPath)
                        .formatter(new VolcengineFormatter())
                        .nativeStructuredOutput(false)
                        .supportsToolChoiceSpecific(false)
                        .providerName("volcengine");

        GenerateOptions userOptions = context.component(GenerateOptions.class);
        GenerateOptions volcengineDefaults = volcengineDefaultOptions(context);
        applyAdvancedOptions(
                builder, context, GenerateOptions.mergeOptions(userOptions, volcengineDefaults));
        return new VolcengineModel(builder.build());
    }

    private static GenerateOptions volcengineDefaultOptions(ModelCreationContext context) {
        Boolean thinkingEnabled = context.getEnableThinking();
        if (thinkingEnabled == null) {
            return null;
        }

        return GenerateOptions.builder()
                .additionalBodyParam(
                        "thinking", Map.of("type", thinkingEnabled ? "enabled" : "disabled"))
                .build();
    }
}
