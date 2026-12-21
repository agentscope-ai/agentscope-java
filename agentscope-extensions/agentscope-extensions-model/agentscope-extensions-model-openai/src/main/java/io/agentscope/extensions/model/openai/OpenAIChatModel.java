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
package io.agentscope.extensions.model.openai;

import io.agentscope.core.formatter.Formatter;
import io.agentscope.core.formatter.JsonSchema;
import io.agentscope.core.formatter.ResponseFormat;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ModelContextWindows;
import io.agentscope.core.model.ModelException;
import io.agentscope.core.model.ModelHttpException;
import io.agentscope.core.model.ModelProvenance;
import io.agentscope.core.model.ModelSchedulers;
import io.agentscope.core.model.ModelUtils;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.model.transport.HttpTransportConfig;
import io.agentscope.core.model.transport.HttpTransportFactory;
import io.agentscope.core.model.transport.ProxyConfig;
import io.agentscope.core.model.transport.ReactorNettyHttpTransport;
import io.agentscope.extensions.model.openai.dto.OpenAIMessage;
import io.agentscope.extensions.model.openai.dto.OpenAIRequest;
import io.agentscope.extensions.model.openai.dto.OpenAIResponse;
import io.agentscope.extensions.model.openai.dto.OpenAIStreamOptions;
import io.agentscope.extensions.model.openai.formatter.OpenAIChatFormatter;
import io.agentscope.extensions.model.openai.formatter.OpenAIReasoningReplayPolicy;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;

/**
 * OpenAI Chat Model using native HTTP API.
 *
 * <p>This implementation uses direct HTTP calls to OpenAI-compatible APIs.
 *
 * <p>Features:
 * <ul>
 *   <li>Streaming and non-streaming modes</li>
 *   <li>Tool calling support</li>
 *   <li>Automatic message format conversion</li>
 *   <li>Timeout and retry configuration</li>
 *   <li>Multi-provider support via different Formatters</li>
 * </ul>
 *
 * <p>Provider-specific behavior is handled by the Formatter. Use the appropriate formatter
 * for your provider:
 * <ul>
 *   <li>{@link OpenAIChatFormatter} - Standard OpenAI GPT models</li>
 *   <li>{@link io.agentscope.extensions.model.openai.compat.deepseek.DeepSeekFormatter} - DeepSeek Chat models</li>
 *   <li>{@link io.agentscope.extensions.model.openai.compat.minimax.MiniMaxFormatter} - MiniMax models</li>
 *   <li>{@link io.agentscope.extensions.model.openai.compat.kimi.KimiFormatter} - Kimi (Moonshot AI) models</li>
 *   <li>{@link io.agentscope.extensions.model.openai.compat.glm.GLMFormatter} - Zhipu GLM models</li>
 * </ul>
 */
public class OpenAIChatModel extends ChatModelBase {

    private static final Logger log = LoggerFactory.getLogger(OpenAIChatModel.class);
    private static final Pattern COMPLETION_TOKEN_MODEL =
            Pattern.compile("(?:o[134]|gpt-5(?:\\.[0-9]+)?)(?:-.+)?");
    private static final GenerateOptions DEFAULT_EXECUTION_OPTIONS =
            GenerateOptions.builder()
                    .executionConfig(
                            ExecutionConfig.mergeConfigs(
                                    ExecutionConfig.builder().maxAttempts(1).build(),
                                    ExecutionConfig.MODEL_DEFAULTS))
                    .build();

    private final OpenAIClient client;
    private final Formatter<OpenAIMessage, OpenAIResponse, OpenAIRequest> formatter;
    private final GenerateOptions configuredOptions;
    private final Boolean strictJsonSchema;

    /**
     * Creates a new OpenAI chat model instance with pre-configured options.
     *
     * @param client            the OpenAI HTTP client
     * @param formatter         the message formatter
     * @param configuredOptions the pre-configured options (can be null for stateless usage)
     */
    private OpenAIChatModel(
            OpenAIClient client,
            Formatter<OpenAIMessage, OpenAIResponse, OpenAIRequest> formatter,
            GenerateOptions configuredOptions,
            Boolean strictJsonSchema) {
        this.client = client != null ? client : new OpenAIClient();
        this.formatter = formatter != null ? formatter : new OpenAIChatFormatter();
        this.configuredOptions = configuredOptions;
        this.strictJsonSchema = strictJsonSchema;
    }

    @Override
    public boolean observesProviderAttempts() {
        return true;
    }

    @Override
    protected Flux<ChatResponse> doStream(
            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        var effective = GenerateOptions.mergeOptions(options, configuredOptions);
        var retryOn = effective.getExecutionConfig().getRetryOn();
        var retryGuard =
                GenerateOptions.builder()
                        .executionConfig(
                                ExecutionConfig.builder()
                                        .retryOn(
                                                error ->
                                                        isRateLimited(error) && retryOn.test(error))
                                        .build())
                        .build();
        return ModelUtils.applyTimeoutAndRetry(
                doStream0(messages, tools, options),
                retryGuard,
                effective,
                configuredOptions.getModelName(),
                OpenAIReasoningReplayPolicy.PROVIDER_OPENAI);
    }

    // A connection error or 5xx can occur after the provider has accepted the POST.
    private static boolean isRateLimited(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof ModelHttpException http && http.getStatusCode() != null) {
                return http.getStatusCode() == 429;
            }
        }
        return false;
    }

    /** Defaults for the managed OpenAI HTTP transport. */
    public static HttpTransportConfig.Builder httpTransportDefaults() {
        return HttpTransportConfig.builder()
                .http2PingInterval(Duration.ofSeconds(10))
                .retryOnConnectionFailure(false);
    }

    protected Flux<ChatResponse> doStream0(
            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {

        // Merge provided options with configured options (provided takes precedence)
        GenerateOptions effectiveOptions = GenerateOptions.mergeOptions(options, configuredOptions);

        if (effectiveOptions == null || effectiveOptions.getModelName() == null) {
            throw new IllegalArgumentException(
                    "modelName must be specified in GenerateOptions or configured in builder");
        }

        String modelName = effectiveOptions.getModelName();
        log.debug("OpenAI API call: model={}", modelName);

        // Determine streaming mode (effectiveOptions.stream takes precedence)
        boolean stream = Boolean.TRUE.equals(effectiveOptions.getStream());

        Instant start = Instant.now();

        // Format messages using formatter (handles provider-specific transformations)
        List<OpenAIMessage> openaiMessages = formatter.format(messages, effectiveOptions);
        OpenAIRequest request =
                buildRequest(modelName, openaiMessages, stream, tools, effectiveOptions);
        boolean canRepairReasoning =
                OpenAIReasoningReplayPolicy.hasModelBoundReasoning(openaiMessages);

        // Make the API call
        return Flux.defer(
                        () -> {
                            AtomicBoolean emitted = new AtomicBoolean(false);
                            Flux<ChatResponse> primary =
                                    executeRequest(request, effectiveOptions, start)
                                            .doOnNext(
                                                    response -> {
                                                        if (hasResponseOutput(response)) {
                                                            emitted.set(true);
                                                        }
                                                    });
                            if (!canRepairReasoning) {
                                return primary;
                            }
                            return primary.onErrorResume(
                                    error ->
                                            !emitted.get()
                                                    && OpenAIReasoningReplayPolicy
                                                            .isReasoningReplayRejection(error),
                                    error -> {
                                        log.warn(
                                                "Model {} rejected replayed reasoning metadata"
                                                        + " before first output; retrying once"
                                                        + " without model-bound reasoning"
                                                        + " metadata: {}",
                                                modelName,
                                                error.getMessage());
                                        List<OpenAIMessage> repairedMessages =
                                                OpenAIReasoningReplayPolicy
                                                        .copyWithoutModelBoundReasoning(
                                                                openaiMessages);
                                        OpenAIRequest repairedRequest =
                                                buildRequest(
                                                        modelName,
                                                        repairedMessages,
                                                        stream,
                                                        tools,
                                                        effectiveOptions);
                                        Map<String, Object> resetMetadata =
                                                Map.of(
                                                        MessageMetadataKeys.REASONING_REPLAY_RESET,
                                                        Boolean.TRUE);
                                        return executeRequest(
                                                        repairedRequest,
                                                        effectiveOptions,
                                                        Instant.now())
                                                .map(
                                                        response ->
                                                                ModelProvenance.attachMetadata(
                                                                        response, resetMetadata));
                                    });
                        })
                .subscribeOn(ModelSchedulers.requests());
    }

    private static boolean hasResponseOutput(ChatResponse response) {
        return response != null
                && response.getContent() != null
                && !response.getContent().isEmpty();
    }

    private OpenAIRequest buildRequest(
            String modelName,
            List<OpenAIMessage> openaiMessages,
            boolean stream,
            List<ToolSchema> tools,
            GenerateOptions effectiveOptions) {
        OpenAIRequest.Builder requestBuilder =
                OpenAIRequest.builder().model(modelName).messages(openaiMessages).stream(stream);

        // Include usage in stream_options for all streaming calls
        // This ensures token usage information is available in the final response chunk
        // Required by OpenAI-compatible APIs like DashScope, Bailian, etc.
        if (stream) {
            requestBuilder.streamOptions(new OpenAIStreamOptions(true));
        }

        OpenAIRequest request = requestBuilder.build();

        // Apply tools to request (formatter handles provider-specific tool format)
        if (tools != null && !tools.isEmpty()) {
            formatter.applyTools(request, tools);
        }

        // Apply generation options (formatter handles provider-specific options)
        formatter.applyOptions(request, effectiveOptions, null);
        applyStrictJsonSchemaDefault(request);

        // Apply tool choice if specified (formatter handles provider-specific tool choice)
        if (effectiveOptions.getToolChoice() != null) {
            formatter.applyToolChoice(request, effectiveOptions.getToolChoice());
        }

        return request;
    }

    private Flux<ChatResponse> executeRequest(
            OpenAIRequest request, GenerateOptions effectiveOptions, Instant start) {
        String apiKey = effectiveOptions.getApiKey();
        String baseUrl = effectiveOptions.getBaseUrl();
        String modelName = effectiveOptions.getModelName();
        if (Boolean.TRUE.equals(effectiveOptions.getStream())) {
            return client.stream(apiKey, baseUrl, request, effectiveOptions)
                    .map(response -> formatter.parseResponse(response, start))
                    .filter(Objects::nonNull);
        }
        try {
            OpenAIResponse response = client.call(apiKey, baseUrl, request, effectiveOptions);
            ChatResponse chatResponse = formatter.parseResponse(response, start);
            return chatResponse != null ? Flux.just(chatResponse) : Flux.empty();
        } catch (Exception e) {
            return Flux.error(
                    new ModelException(
                            "Failed to call OpenAI API: " + e.getMessage(),
                            e,
                            modelName,
                            OpenAIReasoningReplayPolicy.PROVIDER_OPENAI));
        }
    }

    /**
     * Applies the model-level strict JSON schema default without changing a schema that already
     * carries a request-scoped strict value.
     */
    private void applyStrictJsonSchemaDefault(OpenAIRequest request) {
        if (strictJsonSchema == null
                || !(request.getResponseFormat() instanceof ResponseFormat responseFormat)
                || !"json_schema".equals(responseFormat.getType())) {
            return;
        }

        JsonSchema jsonSchema = responseFormat.getJsonSchema();
        if (jsonSchema == null || jsonSchema.getStrict() != null) {
            return;
        }

        request.setResponseFormat(
                ResponseFormat.jsonSchema(
                        JsonSchema.builder()
                                .name(jsonSchema.getName())
                                .description(jsonSchema.getDescription())
                                .schema(jsonSchema.getSchema())
                                .strict(strictJsonSchema)
                                .build()));
    }

    /**
     * Gets the model name for logging and identification.
     *
     * @return the model name, or null if not configured
     */
    @Override
    public String getModelName() {
        return configuredOptions != null ? configuredOptions.getModelName() : null;
    }

    @Override
    public GenerateOptions.Builder outputLimitOptions(int limit) {
        if (configuredOptions == null) {
            return super.outputLimitOptions(limit);
        }
        Map<String, Object> raw = configuredOptions.getAdditionalBodyParams();
        boolean rawCompletion = raw != null && raw.get("max_completion_tokens") != null;
        boolean rawLegacy = raw != null && raw.get("max_tokens") != null;
        // Raw body overrides take precedence over typed defaults and name inference.
        boolean completion =
                (rawCompletion || rawLegacy)
                        ? rawCompletion
                        : configuredOptions.getMaxCompletionTokens() != null
                                || (configuredOptions.getMaxTokens() == null
                                        && COMPLETION_TOKEN_MODEL
                                                .matcher(configuredOptions.getModelName())
                                                .matches());
        GenerateOptions.Builder options =
                completion
                        ? GenerateOptions.builder().maxCompletionTokens(limit)
                        : super.outputLimitOptions(limit);
        // Suppress raw defaults for these keys so the per-request cap is sent exactly once.
        if (rawCompletion) {
            options.additionalBodyParam("max_completion_tokens", null);
        }
        if (rawLegacy) {
            options.additionalBodyParam("max_tokens", null);
        }
        return options;
    }

    @Override
    protected String getProviderName() {
        return OpenAIReasoningReplayPolicy.PROVIDER_OPENAI;
    }

    @Override
    protected String getEndpointFingerprint(GenerateOptions options) {
        GenerateOptions effective = GenerateOptions.mergeOptions(options, configuredOptions);
        return OpenAIReasoningReplayPolicy.endpointFingerprint(effective);
    }

    /** Package-private test seam for verifying model-level strict JSON schema configuration. */
    Boolean getStrictJsonSchema() {
        return strictJsonSchema;
    }

    /**
     * Creates a new builder for OpenAIChatModel.
     *
     * @return a new Builder instance
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Builder for OpenAIChatModel.
     *
     * <p>The built model internally wraps the configuration so that calls without explicit
     * options use the builder-provided values.
     */
    public static class Builder {
        private String apiKey;
        private String modelName;
        private boolean stream = true;
        private GenerateOptions defaultOptions;
        private String baseUrl;
        private String endpointPath;
        private Formatter<OpenAIMessage, OpenAIResponse, OpenAIRequest> formatter;
        private HttpTransport httpTransport;
        private HttpTransportConfig httpTransportConfig;
        private ProxyConfig proxyConfig;
        private int contextWindowSize = -1;
        private Boolean nativeStructuredOutput;
        private Boolean nativeStructuredOutputWithTools;
        private Boolean supportsToolChoiceSpecific;
        private Boolean strictJsonSchema;

        /**
         * Sets the API key for OpenAI authentication.
         *
         * @param apiKey the API key
         * @return this builder instance
         */
        public Builder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        /**
         * Sets the model name to use.
         *
         * @param modelName the model name (e.g., "gpt-4", "gpt-3.5-turbo")
         * @return this builder instance
         */
        public Builder modelName(String modelName) {
            this.modelName = modelName;
            return this;
        }

        /**
         * Sets whether streaming should be enabled.
         *
         * @param stream true to enable streaming, false for non-streaming
         * @return this builder instance
         */
        public Builder stream(boolean stream) {
            this.stream = stream;
            return this;
        }

        /**
         * Sets the default generation options.
         *
         * @param options the default options to use (null for defaults)
         * @return this builder instance
         */
        public Builder generateOptions(GenerateOptions options) {
            this.defaultOptions = options;
            return this;
        }

        /**
         * Sets a custom base URL for OpenAI API.
         *
         * @param baseUrl the base URL (null for default)
         * @return this builder instance
         */
        public Builder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        /**
         * Sets a custom endpoint path for the API request.
         *
         * <p>This allows customization for OpenAI-compatible APIs that use different
         * endpoint paths than the standard OpenAI API (e.g., "/v4/chat/completions",
         * "/api/v1/llm/chat", etc.). When null, the default endpoint path will be used.
         *
         * @param endpointPath the endpoint path (e.g., "/v1/chat/completions")
         * @return this builder instance
         */
        public Builder endpointPath(String endpointPath) {
            this.endpointPath = endpointPath;
            return this;
        }

        /**
         * Sets the message formatter to use.
         *
         * <p>Use provider-specific formatters for different providers:
         * <ul>
         *   <li>{@link OpenAIChatFormatter} - Standard OpenAI GPT models</li>
         *   <li>{@link io.agentscope.extensions.model.openai.compat.deepseek.DeepSeekFormatter} - DeepSeek Chat models</li>
         *   <li>{@link io.agentscope.extensions.model.openai.compat.glm.GLMFormatter} - Zhipu GLM models</li>
         *   <li>{@link io.agentscope.extensions.model.openai.compat.minimax.MiniMaxFormatter} - MiniMax models</li>
         *   <li>{@link io.agentscope.extensions.model.openai.compat.kimi.KimiFormatter} - Kimi (Moonshot AI) models</li>
         * </ul>
         *
         * @param formatter the formatter (null for default OpenAI formatter)
         * @return this builder instance
         */
        public Builder formatter(
                Formatter<OpenAIMessage, OpenAIResponse, OpenAIRequest> formatter) {
            this.formatter = formatter;
            return this;
        }

        /**
         * Sets the HTTP transport to use.
         *
         * <p><b>Note on proxy configuration:</b> Because {@code httpTransport} is a
         * fully-constructed HTTP client instance, its configuration (including proxy)
         * cannot be modified after creation. If you need to configure a proxy, either:
         *
         * <ul>
         *   <li>Use {@link #proxy(ProxyConfig)} without calling {@code httpTransport()},
         *       for simple proxy-only customization.
         *   <li>Configure the proxy directly within the transport's
         *       {@link HttpTransportConfig} when building the transport instance.
         * </ul>
         *
         * <p>If both {@code httpTransport()} and {@code proxy()} are called,
         * {@code httpTransport()} takes full precedence and {@code proxy()} is ignored
         * (a warning is logged at build time).
         *
         * @param httpTransport the HTTP transport (null for default from factory)
         * @return this builder instance
         */
        public Builder httpTransport(HttpTransport httpTransport) {
            this.httpTransport = httpTransport;
            return this;
        }

        /**
         * Configure the managed HTTP transport for this model. Start with
         * {@link OpenAIChatModel#httpTransportDefaults()} to customize selected settings.
         * An explicit {@link #httpTransport(HttpTransport)} takes precedence.
         */
        public Builder httpTransportConfig(HttpTransportConfig config) {
            this.httpTransportConfig = config;
            return this;
        }

        /**
         * Sets the proxy configuration for HTTP traffic.
         *
         * <p><b>Interaction with {@link #httpTransport(HttpTransport)}:</b>
         * Because {@code httpTransport} is a fully-constructed HTTP client instance,
         * its configuration cannot be modified after creation. The final transport is
         * determined as follows:
         *
         * <ul>
         *   <li>If only {@code proxy()} is called: the default {@link ReactorNettyHttpTransport}
         *       is used with the specified proxy configuration applied.
         *   <li>If only {@code httpTransport()} is called: the provided transport is
         *       used as-is (proxy must be configured within the transport's own
         *       {@link HttpTransportConfig}).
         *   <li>If <i>both</i> are called: {@code httpTransport()} takes full precedence.
         *       The {@code proxy()} setting is <b>ignored</b> and a warning is logged.
         *       To configure proxy with a custom transport, set it within the transport's
         *       {@link HttpTransportConfig} directly.
         *   <li>If neither is called: use the shared OpenAI transport or the application override.
         * </ul>
         *
         * @param proxyConfig the proxy configuration (see {@link ProxyConfig})
         * @return this builder instance
         */
        public Builder proxy(ProxyConfig proxyConfig) {
            this.proxyConfig = proxyConfig;
            return this;
        }

        public Builder contextWindowSize(int contextWindowSize) {
            this.contextWindowSize = contextWindowSize;
            return this;
        }

        /**
         * Sets whether this model supports native structured output via
         * {@code response_format}.
         *
         * <p>Defaults to {@code true}, which is correct for OpenAI's own models. Set to
         * {@code false} for OpenAI-compatible providers that do not reliably return
         * schema-constrained JSON through {@code response_format}; the agent will use
         * the {@code generate_response} fallback tool instead.
         *
         * @param nativeStructuredOutput false to disable native structured output
         * @return this builder instance
         */
        public Builder nativeStructuredOutput(boolean nativeStructuredOutput) {
            this.nativeStructuredOutput = nativeStructuredOutput;
            return this;
        }

        /**
         * Sets whether this model correctly handles native structured output
         * ({@code response_format}) alongside tool calling.
         *
         * <p>Defaults to {@code true}, which is correct for OpenAI's own models (GPT-4o, etc.).
         * Set to {@code false} for OpenAI-compatible providers (Kimi, Deepseek, etc.) that
         * prioritise {@code response_format} over tool invocations, causing the model to skip
         * tool calling when both are present.
         *
         * @param nativeStructuredOutputWithTools false to use fallback when tools are present
         * @return this builder instance
         */
        public Builder nativeStructuredOutputWithTools(boolean nativeStructuredOutputWithTools) {
            this.nativeStructuredOutputWithTools = nativeStructuredOutputWithTools;
            return this;
        }

        /**
         * Sets whether this model supports forcing a specific tool call via {@code tool_choice}
         * (i.e. {@link io.agentscope.core.model.ToolChoice.Specific}).
         *
         * <p>Defaults to {@code false} because this builder can target any OpenAI-compatible
         * endpoint. Set to {@code true} only when the endpoint supports forcing a named function
         * via {@code tool_choice}; otherwise the agent will use a prompt reminder when it needs to
         * force the {@code generate_response} tool.
         *
         * @param supportsToolChoiceSpecific false if {@code ToolChoice.Specific} is unsupported
         * @return this builder instance
         */
        public Builder supportsToolChoiceSpecific(boolean supportsToolChoiceSpecific) {
            this.supportsToolChoiceSpecific = supportsToolChoiceSpecific;
            return this;
        }

        /**
         * Sets the default strict value for JSON schema response formats.
         *
         * <p>A request-scoped schema strict value takes precedence over this setting. When this
         * value is {@code null}, the schema's strict value is sent as-is and is omitted when the
         * schema also leaves it unset.
         *
         * @param strictJsonSchema the model-level strict JSON schema setting
         * @return this builder instance
         */
        public Builder strictJsonSchema(Boolean strictJsonSchema) {
            this.strictJsonSchema = strictJsonSchema;
            return this;
        }

        /**
         * Builds the OpenAIChatModel instance.
         *
         * @return configured OpenAIChatModel instance
         * @throws IllegalArgumentException if modelName is not set
         */
        public OpenAIChatModel build() {
            Objects.requireNonNull(modelName, "modelName must be set");

            // Build options from builder fields (these take precedence)
            GenerateOptions.Builder optionsBuilder =
                    GenerateOptions.builder()
                            .apiKey(apiKey)
                            .baseUrl(baseUrl)
                            .modelName(modelName)
                            .stream(stream);

            if (endpointPath != null) {
                optionsBuilder.endpointPath(endpointPath);
            }

            GenerateOptions builderOptions = optionsBuilder.build();

            // Merge with defaultOptions (builder fields take precedence)
            GenerateOptions mergedOptions =
                    GenerateOptions.mergeOptions(builderOptions, defaultOptions);

            // Ensure execution config has defaults
            GenerateOptions effectiveOptions =
                    GenerateOptions.mergeOptions(mergedOptions, DEFAULT_EXECUTION_OPTIONS);

            // Resolve transport
            HttpTransport transport = resolveTransport();
            OpenAIClient client = new OpenAIClient(transport);
            Formatter<OpenAIMessage, OpenAIResponse, OpenAIRequest> fmt =
                    formatter != null ? formatter : new OpenAIChatFormatter();

            OpenAIChatModel model =
                    new OpenAIChatModel(client, fmt, effectiveOptions, strictJsonSchema);
            model.setContextWindowSize(
                    contextWindowSize >= 0
                            ? contextWindowSize
                            : ModelContextWindows.resolve(modelName, ModelContextWindows.OPENAI));
            model.setNativeStructuredOutput(
                    nativeStructuredOutput != null ? nativeStructuredOutput : true);
            if (nativeStructuredOutputWithTools != null) {
                model.setNativeStructuredOutputWithTools(nativeStructuredOutputWithTools);
            }
            if (supportsToolChoiceSpecific != null) {
                model.setSupportsToolChoiceSpecific(supportsToolChoiceSpecific);
            }
            return model;
        }

        /**
         * Resolves the final HttpTransport to use.
         *
         * <p>If {@code httpTransport()} is set, it takes full precedence and
         * {@code proxyConfig} is ignored (with a warning logged). Otherwise,
         * if {@code proxy()} is set, a default transport with the proxy applied
         * is created. Otherwise, the factory manages the default OpenAI transport.
         *
         * @return the resolved HttpTransport
         */
        private HttpTransport resolveTransport() {
            if (httpTransport != null) {
                if (proxyConfig != null) {
                    log.warn(
                            "OpenAIChatModel: both proxy() and httpTransport() are set. "
                                    + "httpTransport() takes precedence, proxy() is ignored. "
                                    + "To configure proxy, use one of the following:\n"
                                    + "  1. Simple: only call proxy() without httpTransport()\n"
                                    + "  2. Advanced: set proxy in HttpTransportConfig when "
                                    + "building a custom HttpTransport");
                }
                return httpTransport;
            }

            if (httpTransportConfig != null || proxyConfig != null) {
                var config =
                        httpTransportConfig != null
                                ? httpTransportConfig
                                : httpTransportDefaults().proxy(proxyConfig).build();
                var transport = new ReactorNettyHttpTransport(config);
                HttpTransportFactory.register(transport);
                return transport;
            }

            return HttpTransportFactory.getDefault(
                    OpenAIChatModel.class,
                    () -> new ReactorNettyHttpTransport(httpTransportDefaults().build()));
        }
    }
}
