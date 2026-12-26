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
package io.agentscope.extensions.model.openai.compat.siliconflow;

import static io.agentscope.extensions.model.openai.OpenAIModelProviderSupport.applyAdvancedOptions;

import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelCreationContext;
import io.agentscope.core.model.spi.ModelProvider;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import java.util.function.Function;

/**
 * SiliconFlow provider registered through {@link java.util.ServiceLoader}.
 *
 * <p>Resolves {@code siliconflow:<model>} ids (including slash-namespaced model names) against
 * SiliconFlow's OpenAI-compatible Chat Completions endpoint. API keys are passed verbatim without
 * prefix checks, supporting both {@code pk-} and {@code sk-} keys.
 */
public final class SiliconFlowModelProvider implements ModelProvider {

    private static final String PREFIX = "siliconflow:";
    public static final String DEFAULT_BASE_URL = "https://api.siliconflow.cn/v1";
    private static final String ENV_API_KEY = "SILICONFLOW_API_KEY";
    private static final String ENV_BASE_URL = "SILICONFLOW_BASE_URL";

    @Override
    public String providerId() {
        return "siliconflow";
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
            throw new IllegalArgumentException("Unsupported SiliconFlow model id: " + modelId);
        }

        ModelCreationContext effectiveContext =
                context != null ? context : ModelCreationContext.empty();
        Function<String, String> effectiveEnv = env != null ? env : System::getenv;

        String apiKey = resolveApiKey(effectiveContext, effectiveEnv);
        if (apiKey == null) {
            throw new IllegalStateException(
                    "Environment variable "
                            + ENV_API_KEY
                            + " is required to auto-create model: "
                            + modelId);
        }
        String modelName = stripToNull(modelId.substring(PREFIX.length()));
        if (modelName == null) {
            throw new IllegalArgumentException("Unsupported SiliconFlow model id: " + modelId);
        }
        String baseUrl = resolveBaseUrl(effectiveContext, effectiveEnv);
        String endpointPath = stripToNull(effectiveContext.getEndpointPath());
        boolean stream = effectiveContext.getStream() != null ? effectiveContext.getStream() : true;

        OpenAIChatModel.Builder builder =
                OpenAIChatModel.builder().apiKey(apiKey).modelName(modelName).stream(stream)
                        .baseUrl(baseUrl)
                        .endpointPath(endpointPath)
                        .formatter(new SiliconFlowFormatter())
                        .nativeStructuredOutput(false)
                        .supportsToolChoiceSpecific(false)
                        .providerName("siliconflow");

        GenerateOptions userOptions = effectiveContext.component(GenerateOptions.class);
        GenerateOptions siliconFlowDefaults = siliconFlowDefaultOptions(effectiveContext);
        applyAdvancedOptions(
                builder,
                effectiveContext,
                GenerateOptions.mergeOptions(userOptions, siliconFlowDefaults));
        return builder.build();
    }

    static String resolveApiKey(ModelCreationContext context, Function<String, String> env) {
        String apiKey = stripToNull(context.getApiKey());
        return apiKey != null ? apiKey : stripToNull(env.apply(ENV_API_KEY));
    }

    static String resolveBaseUrl(ModelCreationContext context, Function<String, String> env) {
        String baseUrl = stripToNull(context.getBaseUrl());
        if (baseUrl != null) {
            return baseUrl;
        }
        String envBaseUrl = stripToNull(env.apply(ENV_BASE_URL));
        return envBaseUrl != null ? envBaseUrl : DEFAULT_BASE_URL;
    }

    private static String stripToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.strip();
    }

    private static GenerateOptions siliconFlowDefaultOptions(ModelCreationContext context) {
        Boolean thinkingEnabled = context.getEnableThinking();
        if (thinkingEnabled == null) {
            return null;
        }
        return GenerateOptions.builder()
                .additionalBodyParam("enable_thinking", thinkingEnabled)
                .build();
    }
}
