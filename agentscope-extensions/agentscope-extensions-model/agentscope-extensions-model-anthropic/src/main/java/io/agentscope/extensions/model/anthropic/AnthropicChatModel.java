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
package io.agentscope.extensions.model.anthropic;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.http.StreamResponse;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.RawMessageStreamEvent;
import io.agentscope.core.formatter.AbstractBaseFormatter;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ModelContextWindows;
import io.agentscope.core.model.ModelException;
import io.agentscope.core.model.ModelSchedulers;
import io.agentscope.core.model.ModelUtils;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.model.transport.ProxyConfig;
import io.agentscope.core.tool.search.ToolSearchMode;
import io.agentscope.extensions.model.anthropic.formatter.AnthropicBaseFormatter;
import io.agentscope.extensions.model.anthropic.formatter.AnthropicChatFormatter;
import io.agentscope.extensions.model.anthropic.formatter.AnthropicMultiAgentFormatter;
import io.agentscope.extensions.model.anthropic.formatter.AnthropicResponseParser;
import io.agentscope.extensions.model.anthropic.formatter.AnthropicToolsHelper;
import io.agentscope.extensions.model.anthropic.tool.AnthropicServerTool;
import java.net.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Exceptions;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Anthropic Chat Model implementation using the official Anthropic Java SDK.
 *
 * <p>
 * This implementation provides complete integration with Anthropic's Messages
 * API, including
 * tool calling, streaming support, and extended thinking features.
 *
 * <p>
 * Important notes:
 *
 * <ul>
 * <li>System messages are handled via the system parameter, not as messages
 * <li>All results for a tool batch must be in one following user message
 * <li>Supports Claude models (claude-3-*, claude-sonnet-*, etc.)
 * </ul>
 */
public class AnthropicChatModel extends ChatModelBase {

    private static final Logger log = LoggerFactory.getLogger(AnthropicChatModel.class);

    private final String baseUrl;
    private final String apiKey;
    private final String modelName;
    private final boolean streamEnabled;
    private final AnthropicClient client;
    private final GenerateOptions defaultOptions;
    private final AnthropicBaseFormatter formatter;
    private final List<AnthropicServerTool> serverTools;

    @Override
    public boolean observesProviderAttempts() {
        return true;
    }

    @Override
    public boolean supportsToolChoiceSpecific() {
        return true;
    }

    public AnthropicChatModel(
            String baseUrl,
            String apiKey,
            String modelName,
            boolean streamEnabled,
            GenerateOptions defaultOptions,
            AnthropicBaseFormatter formatter,
            ProxyConfig proxyConfig,
            String cacheTtl) {
        this(
                baseUrl,
                apiKey,
                null,
                modelName,
                streamEnabled,
                defaultOptions,
                formatter,
                proxyConfig,
                null,
                cacheTtl);
    }

    /**
     * Creates a new Anthropic chat model instance with built-in server tools enabled.
     *
     * @param baseUrl        the base URL for Anthropic API (null for default)
     * @param apiKey         the API key for authentication (null to load from
     *                       ANTHROPIC_API_KEY env var)
     * @param modelName      the model name to use
     * @param streamEnabled  whether streaming should be enabled
     * @param defaultOptions default generation options
     * @param formatter      the message formatter to use (null for default)
     * @param proxyConfig    the proxy configuration (null for no proxy)
     * @param serverTools    Anthropic built-in server tools to enable
     * @param cacheTtl       the TTL for prompt-caching markers (null for default 5m)
     */
    public AnthropicChatModel(
            String baseUrl,
            String apiKey,
            String modelName,
            boolean streamEnabled,
            GenerateOptions defaultOptions,
            AnthropicBaseFormatter formatter,
            ProxyConfig proxyConfig,
            List<AnthropicServerTool> serverTools,
            String cacheTtl) {
        this(
                baseUrl,
                apiKey,
                null,
                modelName,
                streamEnabled,
                defaultOptions,
                formatter,
                proxyConfig,
                serverTools,
                cacheTtl);
    }

    /**
     * Creates an Anthropic chat model with optional bearer token authentication.
     *
     * <p>{@code apiKey} and {@code authToken} are mutually exclusive.
     *
     * @param baseUrl the base URL for the Anthropic API (null for default)
     * @param apiKey the API key for authentication (null to omit)
     * @param authToken the bearer token without the {@code Bearer } prefix (null to omit)
     * @param modelName the model name to use
     * @param streamEnabled whether streaming should be enabled
     * @param defaultOptions default generation options
     * @param formatter the message formatter to use (null for the default formatter)
     * @param proxyConfig the proxy configuration (null for no proxy)
     * @param cacheTtl the TTL for prompt-caching markers (null for default 5m)
     * @throws IllegalArgumentException if both API key and bearer token are configured
     */
    public AnthropicChatModel(
            String baseUrl,
            String apiKey,
            String authToken,
            String modelName,
            boolean streamEnabled,
            GenerateOptions defaultOptions,
            AnthropicBaseFormatter formatter,
            ProxyConfig proxyConfig,
            String cacheTtl) {
        this(
                baseUrl,
                apiKey,
                authToken,
                modelName,
                streamEnabled,
                defaultOptions,
                formatter,
                proxyConfig,
                null,
                cacheTtl);
    }

    /**
     * Creates an Anthropic chat model with optional bearer authentication and built-in server tools.
     *
     * <p>{@code apiKey} and {@code authToken} are mutually exclusive.
     *
     * @param baseUrl the base URL for the Anthropic API (null for default)
     * @param apiKey the API key for authentication (null to omit)
     * @param authToken the bearer token without the {@code Bearer } prefix (null to omit)
     * @param modelName the model name to use
     * @param streamEnabled whether streaming should be enabled
     * @param defaultOptions default generation options
     * @param formatter the message formatter to use (null for the default formatter)
     * @param proxyConfig the proxy configuration (null for no proxy)
     * @param serverTools Anthropic built-in server tools to enable
     * @param cacheTtl the TTL for prompt-caching markers (null for default 5m)
     * @throws IllegalArgumentException if both API key and bearer token are configured
     */
    public AnthropicChatModel(
            String baseUrl,
            String apiKey,
            String authToken,
            String modelName,
            boolean streamEnabled,
            GenerateOptions defaultOptions,
            AnthropicBaseFormatter formatter,
            ProxyConfig proxyConfig,
            List<AnthropicServerTool> serverTools,
            String cacheTtl) {
        if (apiKey != null && authToken != null) {
            throw new IllegalArgumentException(
                    "apiKey and authToken are mutually exclusive; configure only one credential");
        }
        this.baseUrl = baseUrl;
        this.apiKey = apiKey;
        this.modelName = modelName;
        this.streamEnabled = streamEnabled;
        this.defaultOptions =
                defaultOptions != null ? defaultOptions : GenerateOptions.builder().build();
        this.formatter = formatter != null ? formatter : new AnthropicChatFormatter();
        this.serverTools = serverTools != null ? List.copyOf(serverTools) : List.of();
        this.formatter.cacheTtl(cacheTtl);

        // Initialize Anthropic client
        // ModelUtils records each framework retry before invoking the provider.
        AnthropicOkHttpClient.Builder clientBuilder = AnthropicOkHttpClient.builder().maxRetries(0);

        if (apiKey != null) {
            clientBuilder.putHeader("X-Api-Key", apiKey);
        }

        if (authToken != null) {
            clientBuilder.authToken(authToken);
        }

        if (baseUrl != null) {
            clientBuilder.baseUrl(baseUrl);
        }

        // Configure proxy if provided
        if (proxyConfig != null) {
            Proxy proxy = proxyConfig.toJavaProxy();
            clientBuilder.proxy(proxy);
        }

        this.client = clientBuilder.build();
    }

    /**
     * Stream chat completion responses from Anthropic's API.
     *
     * <p>
     * This method internally handles message formatting using the configured
     * formatter. It
     * supports both streaming and non-streaming modes based on the streamEnabled
     * setting.
     *
     * <p>
     * Supports timeout and retry configuration through GenerateOptions.
     *
     * @param messages AgentScope messages to send to the model
     * @param tools    Optional list of tool schemas (null or empty if no tools)
     * @param options  Optional generation options (null to use defaults)
     * @return Flux stream of chat responses
     */
    @Override
    protected Flux<ChatResponse> doStream(
            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        Instant startTime = Instant.now();
        log.debug(
                "Anthropic stream: model={}, messages={}, tools_present={}",
                modelName,
                messages != null ? messages.size() : 0,
                tools != null && !tools.isEmpty());

        Flux<ChatResponse> responseFlux =
                Flux.defer(
                        () -> {
                            try {
                                // Build message create params
                                MessageCreateParams.Builder paramsBuilder =
                                        MessageCreateParams.builder()
                                                .model(modelName)
                                                .maxTokens(4096);

                                GenerateOptions effectiveOptions =
                                        GenerateOptions.mergeOptions(options, defaultOptions);
                                boolean cacheControlEnabled =
                                        effectiveOptions != null
                                                && Boolean.TRUE.equals(
                                                        effectiveOptions.getCacheControl());

                                // Extract and apply system message
                                // (Anthropic-specific requirement);
                                // adds cache_control when prompt caching is enabled
                                formatter.applySystemMessage(
                                        paramsBuilder, messages, cacheControlEnabled);

                                // The leading system message has been applied to the `system`
                                // field above. Exclude it from the message body so the system
                                // prompt isn't sent twice.
                                List<Msg> conversationMessages = messages;
                                if (messages != null
                                        && !messages.isEmpty()
                                        && messages.get(0).getRole() == MsgRole.SYSTEM) {
                                    conversationMessages = messages.subList(1, messages.size());
                                }

                                // Use formatter to convert Msg to Anthropic MessageParam
                                List<MessageParam> formattedMessages;
                                if (usesRequestScopedCacheControl(formatter)) {
                                    int reservedMarkers =
                                            countNonMessageCacheMarkers(
                                                    messages, tools, cacheControlEnabled);
                                    formattedMessages =
                                            formatter.format(
                                                    conversationMessages,
                                                    effectiveOptions,
                                                    reservedMarkers);
                                } else {
                                    formattedMessages = formatter.format(conversationMessages);
                                    if (cacheControlEnabled) {
                                        formattedMessages =
                                                formatter.applyCacheControl(formattedMessages);
                                    }
                                }

                                for (MessageParam param : formattedMessages) {
                                    paramsBuilder.addMessage(param);
                                }

                                // Apply generation options via formatter
                                formatter.applyOptions(paramsBuilder, options, defaultOptions);

                                // Add client and server tools through one path so name
                                // validation, tool choice, and parallel tool use cover both.
                                formatter.applyTools(paramsBuilder, tools, serverTools);

                                // Create the request
                                MessageCreateParams params = paramsBuilder.build();
                                AnthropicToolsHelper.validateMessageHistory(params);

                                if (streamEnabled) {
                                    // Make streaming API call
                                    StreamResponse<RawMessageStreamEvent> streamResponse =
                                            client.messages().createStreaming(params);

                                    // Convert the SDK's Stream to Flux
                                    return AnthropicResponseParser.parseStreamEvents(
                                                    Flux.fromStream(streamResponse.stream()),
                                                    startTime)
                                            .doFinally(
                                                    signalType -> {
                                                        try {
                                                            streamResponse.close();
                                                        } catch (Exception e) {
                                                            log.debug(
                                                                    "Error closing stream"
                                                                            + " response",
                                                                    e);
                                                        }
                                                    });
                                } else {
                                    // For non-streaming, make a single call
                                    // via CompletableFuture
                                    return Mono.fromFuture(client.async().messages().create(params))
                                            .map(
                                                    message ->
                                                            formatter.parseResponse(
                                                                    message, startTime))
                                            .flux();
                                }
                            } catch (Exception e) {
                                return Flux.error(
                                        new ModelException(
                                                "Failed to stream Anthropic API: " + e.getMessage(),
                                                e,
                                                modelName,
                                                "anthropic"));
                            }
                        });

        // Apply timeout and retry if configured
        return ModelUtils.applyTimeoutAndRetry(
                        responseFlux.subscribeOn(
                                streamEnabled
                                        ? ModelSchedulers.streams()
                                        : ModelSchedulers.requests()),
                        options,
                        defaultOptions,
                        modelName,
                        "anthropic")
                .onErrorMap(this::describeServiceError);
    }

    private static boolean usesRequestScopedCacheControl(AnthropicBaseFormatter formatter) {
        Class<?> clazz = formatter.getClass();
        if (clazz == AnthropicChatFormatter.class || clazz == AnthropicMultiAgentFormatter.class) {
            return true;
        }
        Class<?> oneArgDeclarer = findDoFormatDeclarer(clazz, List.class);
        Class<?> twoArgDeclarer = findDoFormatDeclarer(clazz, List.class, GenerateOptions.class);
        if (twoArgDeclarer == null || twoArgDeclarer == AbstractBaseFormatter.class) {
            return false;
        }
        return oneArgDeclarer == null || oneArgDeclarer.isAssignableFrom(twoArgDeclarer);
    }

    private static Class<?> findDoFormatDeclarer(Class<?> start, Class<?>... parameterTypes) {
        for (Class<?> current = start; current != null; current = current.getSuperclass()) {
            try {
                current.getDeclaredMethod("doFormat", parameterTypes);
                return current;
            } catch (NoSuchMethodException ignored) {
                // Walk up superclass chain
            }
        }
        return null;
    }

    private static int countNonMessageCacheMarkers(
            List<Msg> messages, List<ToolSchema> tools, boolean cacheControlEnabled) {
        int markers = 0;
        if (hasSystemCacheMarker(messages, cacheControlEnabled)) {
            markers++;
        }
        if (cacheControlEnabled && tools != null) {
            for (ToolSchema tool : tools) {
                if (!Boolean.TRUE.equals(tool.getDeferLoading())) {
                    markers++;
                    break;
                }
            }
        }
        return markers;
    }

    private static boolean hasSystemCacheMarker(List<Msg> messages, boolean cacheControlEnabled) {
        if (messages == null || messages.isEmpty()) {
            return false;
        }
        Msg first = messages.get(0);
        if (first.getRole() != MsgRole.SYSTEM) {
            return false;
        }
        boolean hasText = false;
        for (ContentBlock block : first.getContent()) {
            if (block instanceof TextBlock tb && tb.getText() != null && !tb.getText().isEmpty()) {
                hasText = true;
                break;
            }
        }
        if (!hasText) {
            return false;
        }
        Object directive =
                first.getMetadata() == null
                        ? null
                        : first.getMetadata().get(MessageMetadataKeys.CACHE_CONTROL);
        if (directive instanceof Boolean value) {
            return value;
        }
        return cacheControlEnabled;
    }

    private Throwable describeServiceError(Throwable error) {
        // Enrich the final failure so retry predicates still receive the original exception.
        boolean exhausted = Exceptions.isRetryExhausted(error);
        Throwable failure = exhausted ? error.getCause() : error;
        Throwable cause = failure instanceof ModelException ? failure.getCause() : failure;
        if (!(cause instanceof AnthropicServiceException serviceError)) {
            return error;
        }

        var code = serviceError.errorCode();
        var requestId = serviceError.requestId();
        if (code.isEmpty() && requestId.isEmpty()) {
            return error;
        }

        StringBuilder message =
                new StringBuilder(
                        Objects.toString(error.getMessage(), "Anthropic API request failed"));
        if (exhausted) {
            message.append(": ").append(failure.getMessage());
        }
        code.ifPresent(value -> message.append(" [error_code=").append(value).append(']'));
        requestId.ifPresent(value -> message.append(" [request_id=").append(value).append(']'));
        if (exhausted) {
            return Exceptions.retryExhausted(message.toString(), failure);
        }
        return new ModelException(message.toString(), cause, modelName, "anthropic");
    }

    /**
     * Gets the model name for logging and identification.
     *
     * @return the model name
     */
    @Override
    public String getModelName() {
        return modelName;
    }

    @Override
    public ToolSearchMode getToolSearchMode() {
        return ToolSearchMode.DEFERRED;
    }

    /**
     * Creates a builder for constructing AnthropicChatModel instances.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /** Builder for AnthropicChatModel. */
    public static class Builder {
        private String baseUrl;
        private String apiKey;
        private String authToken;
        private String modelName = "claude-sonnet-5-5";
        private boolean streamEnabled = true;
        private GenerateOptions defaultOptions;
        private AnthropicBaseFormatter formatter;
        private ProxyConfig proxyConfig;
        private int contextWindowSize = -1;
        private final List<AnthropicServerTool> serverTools = new ArrayList<>();
        private String cacheTtl;

        /**
         * Sets the base URL for the Anthropic API.
         *
         * @param baseUrl the base URL
         * @return this builder
         */
        public Builder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        /**
         * Sets the API key for authentication.
         *
         * @param apiKey the API key
         * @return this builder
         */
        public Builder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        /**
         * Sets the bearer token for authentication with an Anthropic-compatible gateway.
         *
         * <p>The SDK adds the {@code Bearer } prefix to the {@code Authorization} header.
         * Configuring both an API key and a bearer token causes model construction to fail.
         *
         * @param authToken the token without the {@code Bearer } prefix (null to omit)
         * @return this builder
         */
        public Builder authToken(String authToken) {
            this.authToken = authToken;
            return this;
        }

        /**
         * Sets the model name.
         *
         * @param modelName the model name
         * @return this builder
         */
        public Builder modelName(String modelName) {
            this.modelName = modelName;
            return this;
        }

        /**
         * Enables or disables streaming.
         *
         * @param streamEnabled true to enable streaming
         * @return this builder
         */
        public Builder stream(boolean streamEnabled) {
            this.streamEnabled = streamEnabled;
            return this;
        }

        /**
         * Sets default generation options.
         *
         * @param defaultOptions the default options
         * @return this builder
         */
        public Builder defaultOptions(GenerateOptions defaultOptions) {
            this.defaultOptions = defaultOptions;
            return this;
        }

        /**
         * Sets a custom formatter.
         *
         * @param formatter the formatter
         * @return this builder
         */
        public Builder formatter(AnthropicBaseFormatter formatter) {
            this.formatter = formatter;
            return this;
        }

        /**
         * Sets the proxy configuration for HTTP traffic.
         *
         * <p>The Anthropic Java SDK does not support proxy authentication or {@code nonProxyHosts}. Only
         * {@link ProxyConfig#toJavaProxy()} is used; {@code username}, {@code password}, and {@code nonProxyHosts} on
         * {@link ProxyConfig} have no effect.
         *
         * @param proxyConfig the proxy configuration (see {@link ProxyConfig})
         * @return this builder
         */
        public Builder proxy(ProxyConfig proxyConfig) {
            this.proxyConfig = proxyConfig;
            return this;
        }

        /**
         * Sets the TTL for prompt-caching markers (e.g. {@code "1h"}).
         *
         * @param cacheTtl the cache TTL string (null for default 5m ephemeral)
         * @return this builder
         */
        public Builder cacheTtl(String cacheTtl) {
            this.cacheTtl = cacheTtl;
            return this;
        }

        public Builder contextWindowSize(int contextWindowSize) {
            this.contextWindowSize = contextWindowSize;
            return this;
        }

        /**
         * Adds an Anthropic built-in server tool (e.g. web search) to enable on every request.
         * Server tools are executed on Anthropic's infrastructure within a single model call,
         * independently of client tools registered in the toolkit.
         *
         * @param serverTool the server tool definition
         * @return this builder
         */
        public Builder addServerTool(AnthropicServerTool serverTool) {
            if (serverTool != null) {
                this.serverTools.add(serverTool);
            }
            return this;
        }

        /**
         * Builds the AnthropicChatModel instance.
         *
         * @return a new AnthropicChatModel
         */
        public AnthropicChatModel build() {
            AnthropicChatModel model =
                    new AnthropicChatModel(
                            baseUrl,
                            apiKey,
                            authToken,
                            modelName,
                            streamEnabled,
                            defaultOptions,
                            formatter,
                            proxyConfig,
                            serverTools,
                            cacheTtl);
            model.setContextWindowSize(
                    contextWindowSize >= 0
                            ? contextWindowSize
                            : ModelContextWindows.resolve(
                                    modelName, ModelContextWindows.ANTHROPIC));
            return model;
        }
    }
}
