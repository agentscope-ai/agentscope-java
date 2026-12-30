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
package io.agentscope.extensions.model.openai.compat.openrouter;

import static io.agentscope.core.model.ModelProviderSupport.firstNonBlank;
import static io.agentscope.core.model.ModelProviderSupport.trimToNull;
import static io.agentscope.extensions.model.openai.OpenAIModelProviderSupport.applyAdvancedOptions;

import io.agentscope.core.formatter.Formatter;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelCreationContext;
import io.agentscope.core.model.spi.ModelProvider;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.extensions.model.openai.formatter.OpenAIChatFormatter;
import java.util.Map;
import java.util.function.Function;

/**
 * OpenRouter provider registered through {@link java.util.ServiceLoader}.
 *
 * <p>OpenRouter exposes an OpenAI-compatible Chat Completions endpoint, so this provider creates
 * {@link OpenAIChatModel} instances preconfigured for OpenRouter:
 *
 * <ul>
 *   <li>Base URL defaults to {@value #DEFAULT_BASE_URL}
 *   <li>API key is taken from {@link ModelCreationContext#getApiKey()}, then from {@code
 *       OPENROUTER_API_KEY}
 *   <li>Attribution headers default to {@code HTTP-Referer: }{@value #DEFAULT_HTTP_REFERER} and
 *       {@code X-Title: }{@value #DEFAULT_X_TITLE} (overridable case-insensitively via {@link
 *       GenerateOptions#getAdditionalHeaders()}; use {@code X-Title} rather than {@code
 *       X-OpenRouter-Title} to replace the default title header without sending both, and do not
 *       pass {@code null} header values to remove defaults — doing so causes a {@link
 *       NullPointerException} wrapped as {@code OpenAIException} in {@code
 *       ReactorNettyHttpTransport})
 *   <li>Formatter defaults to {@link OpenAIChatFormatter} (a custom {@link Formatter} component in
 *       the {@link ModelCreationContext} takes precedence)
 *   <li>Native structured output and specific {@code tool_choice} default to disabled because
 *       upstream models routed through OpenRouter vary in support; opt in via context options when
 *       needed
 *   <li>Typed routing preferences ({@code models}, {@code provider}, {@code transforms}) can be
 *       supplied via an {@link OpenRouterOptions} component
 * </ul>
 */
public final class OpenRouterModelProvider implements ModelProvider {

    private static final String PREFIX = "openrouter:";

    public static final String DEFAULT_BASE_URL = "https://openrouter.ai/api/v1";
    public static final String DEFAULT_HTTP_REFERER =
            "https://github.com/agentscope-ai/agentscope-java";
    public static final String DEFAULT_X_TITLE = "AgentScope Java";

    @Override
    public String providerId() {
        return "openrouter";
    }

    @Override
    public boolean supports(String modelId) {
        return modelId != null
                && modelId.startsWith(PREFIX)
                && trimToNull(modelId.substring(PREFIX.length())) != null;
    }

    @Override
    public Model create(String modelId) {
        return create(modelId, ModelCreationContext.empty());
    }

    @Override
    public Model create(String modelId, ModelCreationContext context) {
        if (!supports(modelId)) {
            throw new IllegalArgumentException("Unsupported OpenRouter model id: " + modelId);
        }

        String apiKey = resolveApiKey(context, System::getenv);
        if (apiKey == null) {
            throw new IllegalStateException(
                    "Environment variable OPENROUTER_API_KEY is required to auto-create model: "
                            + modelId);
        }
        String modelName = trimToNull(modelId.substring(PREFIX.length()));
        String baseUrl = firstNonBlank(context.getBaseUrl(), DEFAULT_BASE_URL);
        String endpointPath = trimToNull(context.getEndpointPath());
        boolean stream = context.getStream() != null ? context.getStream() : true;

        // OpenRouter routes across heterogeneous upstream providers whose support for strict
        // json_schema response_format and named tool_choice varies; default to AgentScope's
        // portable fallbacks and allow callers to opt in via context options.
        OpenAIChatModel.Builder builder =
                OpenAIChatModel.builder().apiKey(apiKey).modelName(modelName).stream(stream)
                        .baseUrl(baseUrl)
                        .endpointPath(endpointPath)
                        .formatter(new OpenAIChatFormatter())
                        .nativeStructuredOutput(false)
                        .supportsToolChoiceSpecific(false)
                        .providerName("openrouter");

        GenerateOptions userOptions = context.component(GenerateOptions.class);
        GenerateOptions defaults = openRouterDefaultOptions(context);
        applyAdvancedOptions(builder, context, GenerateOptions.mergeOptions(userOptions, defaults));
        return builder.build();
    }

    private static GenerateOptions openRouterDefaultOptions(ModelCreationContext context) {
        GenerateOptions.Builder defaults =
                GenerateOptions.builder()
                        .additionalHeader("HTTP-Referer", DEFAULT_HTTP_REFERER)
                        .additionalHeader("X-Title", DEFAULT_X_TITLE);

        OpenRouterOptions routingOptions = context.component(OpenRouterOptions.class);
        if (routingOptions != null) {
            Map<String, Object> bodyParams = routingOptions.toBodyParams();
            if (!bodyParams.isEmpty()) {
                defaults.additionalBodyParams(bodyParams);
            }
        }
        return defaults.build();
    }

    static String resolveApiKey(ModelCreationContext context, Function<String, String> env) {
        return firstNonBlank(context.getApiKey(), env.apply("OPENROUTER_API_KEY"));
    }
}
