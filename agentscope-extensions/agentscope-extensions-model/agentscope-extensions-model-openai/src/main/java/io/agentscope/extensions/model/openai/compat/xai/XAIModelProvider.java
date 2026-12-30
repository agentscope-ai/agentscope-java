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
package io.agentscope.extensions.model.openai.compat.xai;

import static io.agentscope.core.model.ModelProviderSupport.firstNonBlank;
import static io.agentscope.core.model.ModelProviderSupport.trimToNull;
import static io.agentscope.extensions.model.openai.OpenAIModelProviderSupport.applyAdvancedOptions;

import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelCreationContext;
import io.agentscope.core.model.spi.ModelProvider;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.extensions.model.openai.formatter.OpenAIChatFormatter;
import java.util.function.Function;

/** xAI provider registered through {@link java.util.ServiceLoader}. */
public final class XAIModelProvider implements ModelProvider {

    private static final String PREFIX = "xai:";
    public static final String DEFAULT_BASE_URL = "https://api.x.ai/v1";

    @Override
    public String providerId() {
        return "xai";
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
        return create(modelId, context, System::getenv);
    }

    Model create(String modelId, ModelCreationContext context, Function<String, String> env) {
        if (!supports(modelId)) {
            throw new IllegalArgumentException("Unsupported xAI model id: " + modelId);
        }

        String apiKey = resolveApiKey(context, env);
        if (apiKey == null) {
            throw new IllegalStateException(
                    "Environment variable XAI_API_KEY is required to auto-create model: "
                            + modelId);
        }
        String modelName = trimToNull(modelId.substring(PREFIX.length()));
        if (modelName == null) {
            throw new IllegalArgumentException("Unsupported xAI model id: " + modelId);
        }
        String baseUrl = firstNonBlank(context.getBaseUrl(), DEFAULT_BASE_URL);
        String endpointPath = trimToNull(context.getEndpointPath());
        boolean stream = context.getStream() != null ? context.getStream() : true;
        boolean officialEndpoint = isOfficialEndpoint(baseUrl);

        OpenAIChatModel.Builder builder =
                OpenAIChatModel.builder().apiKey(apiKey).modelName(modelName).stream(stream)
                        .baseUrl(baseUrl)
                        .endpointPath(endpointPath)
                        .formatter(new OpenAIChatFormatter())
                        .nativeStructuredOutput(officialEndpoint)
                        .supportsToolChoiceSpecific(officialEndpoint)
                        .providerName("xai");

        GenerateOptions userOptions = context.component(GenerateOptions.class);
        applyAdvancedOptions(builder, context, userOptions);
        return builder.build();
    }

    static String resolveApiKey(ModelCreationContext context, Function<String, String> env) {
        String apiKey = trimToNull(context.getApiKey());
        return apiKey != null ? apiKey : trimToNull(env.apply("XAI_API_KEY"));
    }

    private static boolean isOfficialEndpoint(String baseUrl) {
        if (baseUrl == null) {
            return false;
        }
        String normalized = baseUrl;
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return DEFAULT_BASE_URL.equals(normalized);
    }
}
