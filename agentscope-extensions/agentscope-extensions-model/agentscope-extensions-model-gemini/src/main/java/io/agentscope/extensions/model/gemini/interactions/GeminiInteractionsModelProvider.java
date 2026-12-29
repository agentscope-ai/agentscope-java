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
package io.agentscope.extensions.model.gemini.interactions;

import static io.agentscope.core.model.ModelProviderSupport.booleanOption;
import static io.agentscope.core.model.ModelProviderSupport.findAssignableComponent;
import static io.agentscope.core.model.ModelProviderSupport.firstNonBlank;
import static io.agentscope.core.model.ModelProviderSupport.intOption;
import static io.agentscope.core.model.ModelProviderSupport.stringOption;

import com.google.auth.oauth2.GoogleCredentials;
import com.google.genai.types.ClientOptions;
import com.google.genai.types.HttpOptions;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelCreationContext;
import io.agentscope.core.model.spi.ModelProvider;
import io.agentscope.core.model.transport.ProxyConfig;
import java.util.regex.Pattern;

/**
 * Gemini Interactions API provider registered through {@link java.util.ServiceLoader} under {@code
 * gemini-interactions:<model>}.
 */
public final class GeminiInteractionsModelProvider implements ModelProvider {

    private static final String PREFIX = GeminiInteractionsConstants.PROVIDER_ID + ":";
    private static final Pattern MODEL_ID = Pattern.compile("gemini-interactions:.+");
    private static final String OPTION_CONTEXT_WINDOW_SIZE = "contextWindowSize";
    private static final String OPTION_PROJECT = "project";
    private static final String OPTION_LOCATION = "location";
    private static final String OPTION_VERTEX_AI = "vertexAI";

    @Override
    public String providerId() {
        return GeminiInteractionsConstants.PROVIDER_ID;
    }

    @Override
    public boolean supports(String modelId) {
        return modelId != null && MODEL_ID.matcher(modelId).matches();
    }

    @Override
    public Model create(String modelId) {
        return create(modelId, ModelCreationContext.empty());
    }

    @Override
    public Model create(String modelId, ModelCreationContext context) {
        if (!supports(modelId)) {
            throw new IllegalArgumentException(
                    "Unsupported Gemini Interactions model id: " + modelId);
        }
        ModelCreationContext effectiveContext =
                context != null ? context : ModelCreationContext.empty();
        if (effectiveContext.getEndpointPath() != null
                && !effectiveContext.getEndpointPath().isBlank()) {
            throw new IllegalArgumentException(
                    "endpointPath override is not supported by GeminiInteractionsModelProvider");
        }

        String modelName = modelId.substring(PREFIX.length());
        GeminiInteractionsChatModel.Builder builder =
                GeminiInteractionsChatModel.builder()
                        .modelName(modelName)
                        .streamEnabled(
                                effectiveContext.getStream() != null
                                        ? effectiveContext.getStream()
                                        : true);

        Boolean vertexAI = booleanOption(effectiveContext, OPTION_VERTEX_AI);
        if (Boolean.TRUE.equals(vertexAI)) {
            String project = stringOption(effectiveContext, OPTION_PROJECT);
            if (project == null) {
                throw new IllegalStateException(
                        "ModelCreationContext option project is required to auto-create Vertex AI"
                                + " model: "
                                + modelId);
            }
            builder.project(project)
                    .location(stringOption(effectiveContext, OPTION_LOCATION))
                    .vertexAI(true);
            GoogleCredentials credentials = effectiveContext.component(GoogleCredentials.class);
            if (credentials != null) {
                builder.credentials(credentials);
            }
        } else {
            String apiKey =
                    firstNonBlank(effectiveContext.getApiKey(), System.getenv("GEMINI_API_KEY"));
            if (apiKey == null) {
                throw new IllegalStateException(
                        "Environment variable GEMINI_API_KEY is required to auto-create model: "
                                + modelId);
            }
            builder.apiKey(apiKey);
            if (Boolean.FALSE.equals(vertexAI)) {
                builder.vertexAI(false);
            }
        }

        String baseUrl =
                firstNonBlank(effectiveContext.getBaseUrl(), System.getenv("GEMINI_BASE_URL"));
        if (baseUrl != null) {
            builder.baseUrl(baseUrl);
        }

        applyAdvancedOptions(builder, effectiveContext);
        return builder.build();
    }

    private static void applyAdvancedOptions(
            GeminiInteractionsChatModel.Builder builder, ModelCreationContext context) {
        HttpOptions httpOptions = context.component(HttpOptions.class);
        if (httpOptions != null) {
            builder.httpOptions(httpOptions);
        }
        ClientOptions clientOptions = context.component(ClientOptions.class);
        if (clientOptions != null) {
            builder.clientOptions(clientOptions);
        }
        GenerateOptions defaultOptions = context.component(GenerateOptions.class);
        if (context.getEnableThinking() != null) {
            GenerateOptions thinkingOpt =
                    GenerateOptions.builder().includeThoughts(context.getEnableThinking()).build();
            defaultOptions = GenerateOptions.mergeOptions(defaultOptions, thinkingOpt);
        }
        if (defaultOptions != null) {
            builder.defaultOptions(defaultOptions);
        }
        ProxyConfig proxyConfig = context.component(ProxyConfig.class);
        if (proxyConfig != null) {
            builder.proxy(proxyConfig);
        }
        InteractionsMultiAgentFormatter formatter =
                findAssignableComponent(context, InteractionsMultiAgentFormatter.class);
        if (formatter != null) {
            builder.formatter(formatter);
        }
        Integer contextWindowSize = intOption(context, OPTION_CONTEXT_WINDOW_SIZE);
        if (contextWindowSize != null) {
            builder.contextWindowSize(contextWindowSize);
        }
    }
}
