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
package io.agentscope.extensions.model.gemini;

import com.google.auth.oauth2.GoogleCredentials;
import com.google.genai.Client;
import com.google.genai.ResponseStream;
import com.google.genai.types.ClientOptions;
import com.google.genai.types.Content;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.GenerateContentResponse;
import com.google.genai.types.HttpOptions;
import com.google.genai.types.ProxyOptions;
import com.google.genai.types.ThinkingConfig;
import io.agentscope.core.formatter.Formatter;
import io.agentscope.core.message.Msg;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ModelContextWindows;
import io.agentscope.core.model.ModelException;
import io.agentscope.core.model.ModelSchedulers;
import io.agentscope.core.model.ModelUtils;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.model.transport.ProxyConfig;
import io.agentscope.extensions.model.gemini.formatter.GeminiChatFormatter;
import io.agentscope.extensions.model.gemini.formatter.GeminiToolsHelper;
import io.agentscope.extensions.model.gemini.tool.GeminiServerTool;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;

/**
 * Gemini Chat Model implementation using the official Google GenAI Java SDK.
 *
 * <p>
 * This implementation provides complete integration with Gemini's Content
 * Generation API,
 * including tool calling and multi-agent conversation support.
 *
 * <p>
 * <b>Supported Features:</b>
 * <ul>
 * <li>Text generation with streaming and non-streaming modes</li>
 * <li>Tool/function calling support</li>
 * <li>Gemini server-side tools</li>
 * <li>Multi-agent conversation with history merging</li>
 * <li>Vision capabilities (images, audio, video)</li>
 * <li>Thinking mode (extended reasoning)</li>
 * </ul>
 */
public class GeminiChatModel extends ChatModelBase {

    private static final Logger log = LoggerFactory.getLogger(GeminiChatModel.class);

    private static final Set<String> GEMINI_4_MODELS =
            Set.of("gemini-4-argon", "gemini-4-carbon", "gemini-4-hydrogen", "gemini-4-neon");
    private static final Set<String> GEMINI_4_XHIGH_MODELS =
            Set.of("gemini-4-hydrogen", "gemini-4-neon");
    private static final int GEMINI_4_MAX_OUTPUT_TOKENS = 65536;

    private final String apiKey;
    private final String modelName;
    private final boolean streamEnabled;
    private final String project;
    private final String location;
    private final Boolean vertexAI;
    private final HttpOptions httpOptions;
    private final GoogleCredentials credentials;
    private final ClientOptions clientOptions;
    private final Client client;
    private final GenerateOptions defaultOptions;
    private final Formatter<Content, GenerateContentResponse, GenerateContentConfig.Builder>
            formatter;
    private final List<GeminiServerTool> serverTools;

    @Override
    public boolean observesProviderAttempts() {
        return true;
    }

    @Override
    public boolean supportsToolChoiceSpecific() {
        return true;
    }

    /**
     * Creates a new Gemini chat model instance.
     *
     * @param apiKey         the API key for authentication (for Gemini API)
     * @param baseUrl        the custom base URL for Gemini API (null for default)
     * @param modelName      the model name to use (e.g., "gemini-2.0-flash",
     *                       "gemini-1.5-pro")
     * @param streamEnabled  whether streaming should be enabled
     * @param project        the Google Cloud project ID (for Vertex AI)
     * @param location       the Google Cloud location (for Vertex AI, e.g.,
     *                       "us-central1")
     * @param vertexAI       whether to use Vertex AI APIs (null for auto-detection)
     * @param httpOptions    HTTP options for the client
     * @param credentials    Google credentials (for Vertex AI)
     * @param clientOptions  client options for the API client
     * @param defaultOptions default generation options
     * @param formatter      the message formatter to use (null for default Gemini
     *                       formatter)
     * @param serverTools    Gemini built-in tools executed by the model provider
     */
    public GeminiChatModel(
            String apiKey,
            String baseUrl,
            String modelName,
            boolean streamEnabled,
            String project,
            String location,
            Boolean vertexAI,
            HttpOptions httpOptions,
            GoogleCredentials credentials,
            ClientOptions clientOptions,
            GenerateOptions defaultOptions,
            Formatter<Content, GenerateContentResponse, GenerateContentConfig.Builder> formatter,
            List<GeminiServerTool> serverTools) {
        this.apiKey = apiKey;
        this.modelName = Objects.requireNonNull(modelName, "Model name is required");
        this.streamEnabled = streamEnabled;
        this.project = project;
        this.location = location;
        this.vertexAI = vertexAI;
        this.httpOptions = resolveHttpOptions(baseUrl, httpOptions);
        this.credentials = credentials;
        this.clientOptions = clientOptions;
        this.defaultOptions =
                defaultOptions != null ? defaultOptions : GenerateOptions.builder().build();
        this.formatter = formatter != null ? formatter : new GeminiChatFormatter();
        this.serverTools = serverTools != null ? List.copyOf(serverTools) : List.of();

        // Initialize Gemini client
        Client.Builder clientBuilder = Client.builder();

        // Configure API key (for Gemini API)
        if (apiKey != null) {
            clientBuilder.apiKey(apiKey);
        }

        // Configure Vertex AI parameters
        if (project != null) {
            clientBuilder.project(project);
        }
        if (location != null) {
            clientBuilder.location(location);
        }
        if (vertexAI != null) {
            clientBuilder.vertexAI(vertexAI);
        }
        if (credentials != null) {
            clientBuilder.credentials(credentials);
        }

        // Configure HTTP and client options
        if (this.httpOptions != null) {
            clientBuilder.httpOptions(this.httpOptions);
        }
        if (clientOptions != null) {
            clientBuilder.clientOptions(clientOptions);
        }

        this.client = clientBuilder.build();
    }

    /**
     * Creates a new Gemini chat model instance.
     *
     * <p>This overload preserves the pre-server-tools API and configures no server-side tools.
     *
     * @param apiKey         the API key for authentication (for Gemini API)
     * @param baseUrl        the custom base URL for Gemini API (null for default)
     * @param modelName      the model name to use (e.g., "gemini-2.0-flash",
     *                       "gemini-1.5-pro")
     * @param streamEnabled  whether streaming should be enabled
     * @param project        the Google Cloud project ID (for Vertex AI)
     * @param location       the Google Cloud location (for Vertex AI, e.g.,
     *                       "us-central1")
     * @param vertexAI       whether to use Vertex AI APIs (null for auto-detection)
     * @param httpOptions    HTTP options for the client
     * @param credentials    Google credentials (for Vertex AI)
     * @param clientOptions  client options for the API client
     * @param defaultOptions default generation options
     * @param formatter      the message formatter to use (null for default Gemini
     *                       formatter)
     */
    public GeminiChatModel(
            String apiKey,
            String baseUrl,
            String modelName,
            boolean streamEnabled,
            String project,
            String location,
            Boolean vertexAI,
            HttpOptions httpOptions,
            GoogleCredentials credentials,
            ClientOptions clientOptions,
            GenerateOptions defaultOptions,
            Formatter<Content, GenerateContentResponse, GenerateContentConfig.Builder> formatter) {
        this(
                apiKey,
                baseUrl,
                modelName,
                streamEnabled,
                project,
                location,
                vertexAI,
                httpOptions,
                credentials,
                clientOptions,
                defaultOptions,
                formatter,
                null);
    }

    /**
     * Creates a new Gemini chat model instance using the default endpoint configuration.
     *
     * <p>This overload passes {@code null} for {@code baseUrl}, allowing the SDK to use its
     * default endpoint behavior for either Gemini API or Vertex AI, depending on the provided
     * configuration.
     *
     * @param apiKey         the API key for authentication (for Gemini API)
     * @param modelName      the model name to use (e.g., "gemini-2.0-flash",
     *                       "gemini-1.5-pro")
     * @param streamEnabled  whether streaming should be enabled
     * @param project        the Google Cloud project ID (for Vertex AI)
     * @param location       the Google Cloud location (for Vertex AI, e.g.,
     *                       "us-central1")
     * @param vertexAI       whether to use Vertex AI APIs (null for auto-detection)
     * @param httpOptions    HTTP options for the client
     * @param credentials    Google credentials (for Vertex AI)
     * @param clientOptions  client options for the API client
     * @param defaultOptions default generation options
     * @param formatter      the message formatter to use (null for default Gemini
     *                       formatter)
     */
    public GeminiChatModel(
            String apiKey,
            String modelName,
            boolean streamEnabled,
            String project,
            String location,
            Boolean vertexAI,
            HttpOptions httpOptions,
            GoogleCredentials credentials,
            ClientOptions clientOptions,
            GenerateOptions defaultOptions,
            Formatter<Content, GenerateContentResponse, GenerateContentConfig.Builder> formatter) {
        this(
                apiKey,
                null,
                modelName,
                streamEnabled,
                project,
                location,
                vertexAI,
                httpOptions,
                credentials,
                clientOptions,
                defaultOptions,
                formatter,
                null);
    }

    private static HttpOptions resolveHttpOptions(String baseUrl, HttpOptions httpOptions) {
        if (baseUrl == null) {
            return httpOptions;
        }
        if (httpOptions == null) {
            return HttpOptions.builder().baseUrl(baseUrl).build();
        }
        return httpOptions.toBuilder().baseUrl(baseUrl).build();
    }

    /**
     * Builds the provider request configuration.
     */
    GenerateContentConfig buildGenerateContentConfig(
            List<ToolSchema> tools, GenerateOptions options) {
        GenerateContentConfig.Builder configBuilder = GenerateContentConfig.builder();
        GenerateOptions effectiveOptions = GenerateOptions.mergeOptions(options, defaultOptions);

        if (tools != null && !tools.isEmpty()) {
            formatter.applyTools(configBuilder, tools);
            if (effectiveOptions.getToolChoice() != null) {
                formatter.applyToolChoice(configBuilder, effectiveOptions.getToolChoice());
            }
        }

        if (isGemini4Model(modelName)) {
            effectiveOptions = prepareGemini4Options(effectiveOptions);
            formatter.applyOptions(configBuilder, effectiveOptions, null);
        } else {
            formatter.applyOptions(configBuilder, options, defaultOptions);
        }
        applyThinkingConfig(configBuilder, effectiveOptions);
        return GeminiToolsHelper.mergeServerTools(configBuilder.build(), serverTools);
    }

    /**
     * Whether the model belongs to the Gemini 4 family ({@code argon}, {@code carbon},
     * {@code hydrogen}, {@code neon}), including qualified API names such as
     * {@code models/gemini-4-argon}.
     */
    static boolean isGemini4Model(String modelName) {
        if (modelName == null) {
            return false;
        }
        String baseName = modelName.substring(modelName.lastIndexOf('/') + 1);
        return GEMINI_4_MODELS.contains(baseName);
    }

    /**
     * Validates and sanitizes effective options for Gemini 4 models.
     *
     * <p>Gemini 4 rejects {@code thinkingBudget}, only accepts {@code thinkingLevel} values
     * {@code low}/{@code medium}/{@code high} (plus {@code xhigh} on {@code hydrogen} and
     * {@code neon}), caps {@code maxOutputTokens} at 65536, and ignores sampling parameters.
     */
    private GenerateOptions prepareGemini4Options(GenerateOptions options) {
        if (options.getThinkingBudget() != null) {
            throw new IllegalArgumentException(
                    "Gemini 4 models require thinking_level instead of thinking_budget.");
        }
        String reasoningEffort = options.getReasoningEffort();
        if (reasoningEffort != null) {
            String normalized = normalizeReasoningEffort(reasoningEffort);
            List<String> allowedLevels = allowedGemini4ThinkingLevels();
            if (!allowedLevels.contains(normalized.toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException(
                        modelName
                                + " thinking_level must be one of "
                                + String.join(", ", allowedLevels)
                                + ".");
            }
        }

        Integer maxTokens = options.getMaxTokens();
        if (maxTokens != null && maxTokens > GEMINI_4_MAX_OUTPUT_TOKENS) {
            log.warn(
                    "Gemini 4 max_output_tokens must not exceed {}; clamping {} to {}.",
                    GEMINI_4_MAX_OUTPUT_TOKENS,
                    maxTokens,
                    GEMINI_4_MAX_OUTPUT_TOKENS);
            maxTokens = GEMINI_4_MAX_OUTPUT_TOKENS;
        }
        if (options.getTemperature() != null) {
            log.warn("Gemini 4 models ignore temperature; the parameter will not be sent.");
        }
        if (options.getTopP() != null) {
            log.warn("Gemini 4 models ignore top_p; the parameter will not be sent.");
        }
        if (options.getTopK() != null) {
            log.warn("Gemini 4 models ignore top_k; the parameter will not be sent.");
        }

        return GenerateOptions.builder()
                .apiKey(options.getApiKey())
                .baseUrl(options.getBaseUrl())
                .endpointPath(options.getEndpointPath())
                .modelName(options.getModelName())
                .stream(options.getStream())
                .maxTokens(maxTokens)
                .maxCompletionTokens(options.getMaxCompletionTokens())
                .frequencyPenalty(options.getFrequencyPenalty())
                .presencePenalty(options.getPresencePenalty())
                .reasoningEffort(options.getReasoningEffort())
                .includeThoughts(options.getIncludeThoughts())
                .executionConfig(options.getExecutionConfig())
                .toolChoice(options.getToolChoice())
                .seed(options.getSeed())
                .cacheControl(options.getCacheControl())
                .parallelToolCalls(options.getParallelToolCalls())
                .responseFormat(options.getResponseFormat())
                .additionalHeaders(options.getAdditionalHeaders())
                .additionalBodyParams(options.getAdditionalBodyParams())
                .additionalQueryParams(options.getAdditionalQueryParams())
                .build();
    }

    private List<String> allowedGemini4ThinkingLevels() {
        String baseName = modelName.substring(modelName.lastIndexOf('/') + 1);
        return GEMINI_4_XHIGH_MODELS.contains(baseName)
                ? List.of("low", "medium", "high", "xhigh")
                : List.of("low", "medium", "high");
    }

    /** Maps thinking options directly to the Gemini request configuration. */
    private void applyThinkingConfig(
            GenerateContentConfig.Builder configBuilder, GenerateOptions options) {
        Integer thinkingBudget = options.getThinkingBudget();
        Boolean includeThoughts = options.getIncludeThoughts();
        String reasoningEffort = options.getReasoningEffort();

        if (thinkingBudget == null && includeThoughts == null && reasoningEffort == null) {
            return;
        }

        ThinkingConfig.Builder builder = ThinkingConfig.builder();
        if (includeThoughts != null) {
            builder.includeThoughts(includeThoughts);
        }
        if (thinkingBudget != null) {
            builder.thinkingBudget(thinkingBudget);
        }
        if (reasoningEffort != null) {
            builder.thinkingLevel(normalizeReasoningEffort(reasoningEffort));
        }
        configBuilder.thinkingConfig(builder.build());
    }

    private static String normalizeReasoningEffort(String reasoningEffort) {
        return reasoningEffort.trim().toUpperCase(Locale.ROOT);
    }

    /**
     * Stream chat completion responses from Gemini's API.
     *
     * <p>
     * This method internally handles message formatting using the configured
     * formatter.
     * When streaming is enabled, it returns incremental responses as they arrive.
     * When streaming is disabled, it returns a single complete response.
     *
     * @param messages AgentScope messages to send to the model
     * @param tools    Optional list of tool schemas (null or empty if no tools)
     * @param options  Optional generation options (null to use defaults)
     * @return Flux stream of chat responses
     */
    @Override
    protected Flux<ChatResponse> doStream(
            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        return ModelUtils.applyTimeoutAndRetry(
                doStream0(messages, tools, options), options, defaultOptions, modelName, "gemini");
    }

    protected Flux<ChatResponse> doStream0(
            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        Instant startTime = Instant.now();
        log.debug(
                "Gemini stream: model={}, messages={}, tools_present={}, streaming={}",
                modelName,
                messages != null ? messages.size() : 0,
                tools != null && !tools.isEmpty(),
                streamEnabled);

        return Flux.defer(
                        () -> {
                            try {
                                // Use formatter to convert Msg to Gemini
                                // Content
                                List<Content> formattedMessages = formatter.format(messages);

                                GenerateContentConfig config =
                                        buildGenerateContentConfig(tools, options);

                                // Choose API based on streaming flag
                                if (streamEnabled) {
                                    // Use streaming API
                                    ResponseStream<GenerateContentResponse> responseStream =
                                            client.models.generateContentStream(
                                                    modelName, formattedMessages, config);

                                    // Convert ResponseStream to Flux
                                    return Flux.fromIterable(responseStream)
                                            .map(
                                                    response ->
                                                            formatter.parseResponse(
                                                                    response, startTime))
                                            .doFinally(
                                                    signalType -> {
                                                        // Close the stream
                                                        // when done
                                                        try {
                                                            responseStream.close();
                                                        } catch (Exception e) {
                                                            log.warn(
                                                                    "Error closing"
                                                                            + " response"
                                                                            + " stream: {}",
                                                                    e.getMessage());
                                                        }
                                                    });
                                } else {
                                    // Use non-streaming API
                                    GenerateContentResponse response =
                                            client.models.generateContent(
                                                    modelName, formattedMessages, config);

                                    // Parse response using formatter
                                    ChatResponse chatResponse =
                                            formatter.parseResponse(response, startTime);

                                    return Flux.just(chatResponse);
                                }

                            } catch (Exception e) {
                                log.error("Gemini API call failed: {}", e.getMessage(), e);
                                return Flux.error(
                                        new ModelException(
                                                "Gemini API call failed: " + e.getMessage(), e));
                            }
                        })
                .subscribeOn(streamEnabled ? ModelSchedulers.streams() : ModelSchedulers.requests())
                .publishOn(ModelSchedulers.responses(), 32);
    }

    @Override
    public String getModelName() {
        return modelName;
    }

    /**
     * Close the Gemini client.
     */
    public void close() {
        try {
            if (client != null) {
                client.close();
            }
        } catch (Exception e) {
            log.warn("Error closing Gemini client: {}", e.getMessage());
        }
    }

    /**
     * Creates a new builder for GeminiChatModel.
     *
     * @return a new Builder instance
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Builder for creating GeminiChatModel instances.
     */
    public static class Builder {
        private String apiKey;
        private String baseUrl;
        private String modelName = "gemini-3.8-flash";
        private boolean streamEnabled = true;
        private String project;
        private String location;
        private Boolean vertexAI;
        private HttpOptions httpOptions;
        private GoogleCredentials credentials;
        private ClientOptions clientOptions;
        private GenerateOptions defaultOptions;
        private Formatter<Content, GenerateContentResponse, GenerateContentConfig.Builder>
                formatter;
        private List<GeminiServerTool> serverTools;
        private ProxyConfig proxyConfig;
        private int contextWindowSize = -1;

        /**
         * Sets the API key (for Gemini API).
         *
         * @param apiKey the Gemini API key
         * @return this builder
         */
        public Builder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        /**
         * Sets the custom base URL (for Gemini API).
         *
         * @param baseUrl the custom Gemini API base URL
         * @return this builder
         */
        public Builder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        /**
         * Sets the model name.
         *
         * @param modelName the model name (default: "gemini-3.8-flash")
         * @return this builder
         */
        public Builder modelName(String modelName) {
            this.modelName = modelName;
            return this;
        }

        /**
         * Sets whether streaming is enabled.
         *
         * @param streamEnabled true to enable streaming (default: false)
         * @return this builder
         */
        public Builder streamEnabled(boolean streamEnabled) {
            this.streamEnabled = streamEnabled;
            return this;
        }

        /**
         * Sets the Google Cloud project ID (for Vertex AI).
         *
         * @param project the project ID
         * @return this builder
         */
        public Builder project(String project) {
            this.project = project;
            return this;
        }

        /**
         * Sets the Google Cloud location (for Vertex AI).
         *
         * @param location the location (e.g., "us-central1")
         * @return this builder
         */
        public Builder location(String location) {
            this.location = location;
            return this;
        }

        /**
         * Sets whether to use Vertex AI APIs.
         *
         * @param vertexAI true to use Vertex AI, false for Gemini API
         * @return this builder
         */
        public Builder vertexAI(boolean vertexAI) {
            this.vertexAI = vertexAI;
            return this;
        }

        /**
         * Sets the HTTP options for the client.
         *
         * @param httpOptions the HTTP options
         * @return this builder
         */
        public Builder httpOptions(HttpOptions httpOptions) {
            this.httpOptions = httpOptions;
            return this;
        }

        /**
         * Sets the Google credentials (for Vertex AI).
         *
         * @param credentials the Google credentials
         * @return this builder
         */
        public Builder credentials(GoogleCredentials credentials) {
            this.credentials = credentials;
            return this;
        }

        /**
         * Sets the client options.
         *
         * @param clientOptions the client options
         * @return this builder
         */
        public Builder clientOptions(ClientOptions clientOptions) {
            this.clientOptions = clientOptions;
            return this;
        }

        /**
         * Sets the default generation options.
         *
         * @param defaultOptions the default options
         * @return this builder
         */
        public Builder defaultOptions(GenerateOptions defaultOptions) {
            this.defaultOptions = defaultOptions;
            return this;
        }

        /**
         * Sets the formatter.
         *
         * @param formatter the formatter to use
         * @return this builder
         */
        public Builder formatter(
                Formatter<Content, GenerateContentResponse, GenerateContentConfig.Builder>
                        formatter) {
            this.formatter = formatter;
            return this;
        }

        /**
         * Sets the Gemini built-in tools that are executed by the model provider.
         *
         * @param serverTools Gemini server-side tools
         * @return this builder
         */
        public Builder serverTools(List<GeminiServerTool> serverTools) {
            this.serverTools = serverTools;
            return this;
        }

        /**
         * Sets the proxy configuration for HTTP traffic.
         *
         * <p><b>Interaction with {@link #clientOptions(ClientOptions)}:</b>
         * This method performs a <i>smart merge</i> rather than simple overwriting.
         * The final {@code ClientOptions} passed to the Google SDK client is determined as follows:
         *
         * <ul>
         *   <li>If only {@code proxy()} is called: a new {@code ClientOptions} is created
         *       containing only the proxy settings.
         *   <li>If only {@code clientOptions()} is called: the provided options are used as-is.
         *   <li>If <i>both</i> are called:
         *       <ul>
         *         <li>If the provided {@code ClientOptions} does <b>not</b> already contain
         *             proxy settings ({@code clientOptions.getProxyOptions().isEmpty()}), the
         *             proxy from {@code proxy()} is <b>merged into</b> the existing options
         *             (preserving connection pool, etc.).
         *         <li>If the provided {@code ClientOptions} <b>already contains</b> proxy settings,
         *             those take precedence. A warning is logged, and the {@code proxy()} setting
         *             is silently ignored to avoid conflicting configurations.
         *       </ul>
         *   <li>If neither is called: no proxy configuration is applied.
         * </ul>
         *
         * <p><b>Note:</b> The {@code nonProxyHosts} field from {@link ProxyConfig} is <b>not
         * supported</b> by the Google GenAI SDK. When converting, this field will be lost.
         * If host exclusion is required, consider setting {@code http.nonProxyHosts} as a
         * JVM system property.
         *
         * @param proxyConfig the proxy configuration (see {@link ProxyConfig})
         * @return this builder
         */
        public Builder proxy(ProxyConfig proxyConfig) {
            this.proxyConfig = proxyConfig;
            return this;
        }

        /**
         * Builds the GeminiChatModel instance.
         *
         * <p><b>Proxy smart merge:</b> If both {@link #proxy(ProxyConfig)} and
         * {@link #clientOptions(ClientOptions)} are set, this method performs a smart merge:
         * if the provided {@code ClientOptions} does not already contain proxy settings,
         * the proxy from {@code proxy()} is merged into it (preserving connection pool, etc.).
         * If {@code ClientOptions} already has proxy configured, it takes precedence and
         * a warning is logged.
         *
         * @return a new GeminiChatModel
         */
        public Builder contextWindowSize(int contextWindowSize) {
            this.contextWindowSize = contextWindowSize;
            return this;
        }

        public GeminiChatModel build() {
            ClientOptions resolvedClientOptions = resolveClientOptions();
            GeminiChatModel model =
                    new GeminiChatModel(
                            apiKey,
                            baseUrl,
                            modelName,
                            streamEnabled,
                            project,
                            location,
                            vertexAI,
                            httpOptions,
                            credentials,
                            resolvedClientOptions,
                            ModelUtils.ensureDefaultExecutionConfig(defaultOptions),
                            formatter,
                            serverTools);
            model.setContextWindowSize(
                    contextWindowSize >= 0
                            ? contextWindowSize
                            : ModelContextWindows.resolve(modelName, ModelContextWindows.GEMINI));
            return model;
        }

        /**
         * Resolves the final ClientOptions by merging proxy() and clientOptions().
         *
         * @return the resolved ClientOptions
         */
        private ClientOptions resolveClientOptions() {
            if (proxyConfig == null) {
                // No proxy set, return clientOptions as-is
                return clientOptions;
            }

            ProxyOptions googleProxy = toGoogleProxy(proxyConfig);

            if (clientOptions == null) {
                // Only proxy() called, create new ClientOptions with proxy
                return ClientOptions.builder().proxyOptions(googleProxy).build();
            }

            if (clientOptions.proxyOptions().isEmpty()) {
                // clientOptions set but no proxy configured → merge proxy into it
                return clientOptions.toBuilder().proxyOptions(googleProxy).build();
            }

            // Both have proxy settings → clientOptions takes precedence, warn user
            log.warn(
                    "GeminiChatModel: both proxy() and clientOptions.proxyOptions() are set. "
                            + "clientOptions.proxyOptions() takes precedence, proxy() is ignored.");
            return clientOptions;
        }

        /**
         * Converts agentscope ProxyConfig to Google SDK ProxyOptions.
         *
         * <p><b>Note:</b> The {@code nonProxyHosts} field from ProxyConfig is not supported
         * by the Google GenAI SDK and will be lost during conversion.
         *
         * @param config the agentscope proxy configuration
         * @return the Google SDK ProxyOptions
         */
        private static ProxyOptions toGoogleProxy(ProxyConfig config) {
            ProxyOptions.Builder builder =
                    ProxyOptions.builder().host(config.getHost()).port(config.getPort());

            // Map proxy type using ProxyType.Known enum
            switch (config.getType()) {
                case SOCKS4:
                case SOCKS5:
                    builder.type(com.google.genai.types.ProxyType.Known.SOCKS);
                    break;
                default:
                    builder.type(com.google.genai.types.ProxyType.Known.HTTP);
            }

            // Add authentication if present
            if (config.hasAuthentication()) {
                builder.username(config.getUsername()).password(config.getPassword());
            }

            return builder.build();
        }
    }
}
