/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.extensions.model.ollama;

import com.fasterxml.jackson.core.type.TypeReference;
import io.agentscope.core.formatter.Formatter;
import io.agentscope.core.formatter.JsonSchema;
import io.agentscope.core.formatter.ResponseFormat;
import io.agentscope.core.message.Msg;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ModelSchedulers;
import io.agentscope.core.model.ModelUtils;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.model.transport.HttpTransportConfig;
import io.agentscope.core.model.transport.HttpTransportFactory;
import io.agentscope.core.model.transport.ProxyConfig;
import io.agentscope.core.model.transport.ReactorNettyHttpTransport;
import io.agentscope.core.util.JsonException;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.model.ollama.dto.OllamaMessage;
import io.agentscope.extensions.model.ollama.dto.OllamaRequest;
import io.agentscope.extensions.model.ollama.dto.OllamaResponse;
import io.agentscope.extensions.model.ollama.formatter.OllamaChatFormatter;
import io.agentscope.extensions.model.ollama.formatter.OllamaMultiAgentFormatter;
import io.agentscope.extensions.model.ollama.options.OllamaOptions;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;

/**
 * AgentScope ChatModel implementation for Ollama.
 * Provides integration with local Ollama instances via HTTP API.
 *
 * <p>This class implements the AgentScope {@link ChatModelBase} interface for Ollama models,
 * supporting both synchronous and streaming chat operations, tool usage, and custom Ollama options.
 *
 * <p>Key features:
 * <ul>
 *   <li>Support for both {@link GenerateOptions} and Ollama-specific {@link OllamaOptions}</li>
 *   <li>Integration with AgentScope's message formatting system</li>
 *   <li>Streaming response support via Project Reactor's Flux</li>
 *   <li>Tool usage and function calling capabilities</li>
 *   <li>Configurable message formatters (OllamaChatFormatter, OllamaMultiAgentFormatter)</li>
 *   <li>Automatic timeout and retry mechanisms</li>
 * </ul>
 *
 */
public class OllamaChatModel extends ChatModelBase {
    private static final Logger log = LoggerFactory.getLogger(OllamaChatModel.class);

    private final String modelName;
    private final boolean stream;
    private final OllamaHttpClient httpClient;
    private final OllamaOptions defaultOptions;
    private final Formatter<OllamaMessage, OllamaResponse, OllamaRequest> formatter;

    /**
     * Creates a new OllamaChatModel.
     *
     * @param modelName The name of the model to use (e.g., "llama2", "mistral").
     * @param baseUrl The base URL of the Ollama server (e.g. "http://localhost:11434").
     * @param defaultOptions Default configuration options.
     * @param formatter The message formatter to use.
     * @param httpTransport The HTTP transport to use.
     */
    public OllamaChatModel(
            String modelName,
            String baseUrl,
            OllamaOptions defaultOptions,
            Formatter<OllamaMessage, OllamaResponse, OllamaRequest> formatter,
            HttpTransport httpTransport) {
        this(modelName, baseUrl, defaultOptions, formatter, httpTransport, true);
    }

    /**
     * Creates a new OllamaChatModel with an explicit streaming mode.
     */
    public OllamaChatModel(
            String modelName,
            String baseUrl,
            OllamaOptions defaultOptions,
            Formatter<OllamaMessage, OllamaResponse, OllamaRequest> formatter,
            HttpTransport httpTransport,
            boolean stream) {
        this.modelName = modelName;
        this.defaultOptions =
                defaultOptions != null ? defaultOptions : OllamaOptions.builder().build();
        this.formatter = formatter != null ? formatter : new OllamaChatFormatter();
        this.stream = stream;
        setNativeStructuredOutput(true);
        setNativeStructuredOutputWithTools(false);

        HttpTransport transport =
                httpTransport != null ? httpTransport : HttpTransportFactory.getDefault();
        this.httpClient = new OllamaHttpClient(transport, baseUrl);
    }

    /**
     * Creates a new OllamaChatModel with default settings.
     *
     * @param modelName The name of the model to use.
     * @param baseUrl The base URL of the Ollama server.
     * @param defaultOptions Default configuration options.
     */
    public OllamaChatModel(String modelName, String baseUrl, OllamaOptions defaultOptions) {
        this(modelName, baseUrl, defaultOptions, null, null);
    }

    /**
     * Creates a new builder for OllamaChatModel.
     *
     * @return A new Builder instance.
     */
    public static Builder builder() {
        return new Builder();
    }

    @Override
    public boolean observesProviderAttempts() {
        return true;
    }

    @Override
    public String getModelName() {
        return this.modelName;
    }

    @Override
    public GenerateOptions getDefaultOptions() {
        return withSchemaProjection(defaultOptions.toGenerateOptions(), defaultOptions.getFormat());
    }

    @Override
    public GenerateOptions resolveOptions(GenerateOptions requestOptions) {
        OllamaOptions effective =
                requestOptions == null ? defaultOptions : defaultOptions.merge(requestOptions);
        GenerateOptions converted =
                withSchemaProjection(effective.toGenerateOptions(), effective.getFormat());
        // The raw format loses the schema wrapper (and its name), so an explicit request
        // format is merged back over the projection.
        return requestOptions != null && requestOptions.getResponseFormat() != null
                ? GenerateOptions.mergeOptions(requestOptions, converted)
                : converted;
    }

    /**
     * Mirrors the send path's effective {@code format} semantics: the request only clears the
     * default schema when it maps to a non-null format (json_schema, json_object, or a raw
     * {@code format} body parameter), exactly as {@code fromGenerateOptions} and
     * {@code additionalBodyParams} behave before the default merge. The converted options keep
     * every mapped field; an object-shaped format is additionally projected as the response
     * format the budget prices.
     */
    private static GenerateOptions withSchemaProjection(GenerateOptions converted, Object format) {
        ResponseFormat schemaFormat = objectSchemaFormat(format);
        if (schemaFormat == null) {
            return converted;
        }
        return GenerateOptions.mergeOptions(
                GenerateOptions.builder().responseFormat(schemaFormat).build(), converted);
    }

    /**
     * Recognizes a raw {@code format} whose JSON representation is an object, i.e. the schema the
     * provider actually sends. Values like {@code "json"}, arrays or scalars carry no schema and
     * are left to the send path untouched.
     */
    private static ResponseFormat objectSchemaFormat(Object format) {
        Map<String, Object> schema = toSchemaMap(format);
        return schema == null
                ? null
                : ResponseFormat.jsonSchema(JsonSchema.builder().schema(schema).build());
    }

    private static Map<String, Object> toSchemaMap(Object format) {
        if (format instanceof Map<?, ?> schemaMap) {
            @SuppressWarnings("unchecked")
            Map<String, Object> schema = (Map<String, Object>) schemaMap;
            return schema;
        }
        if (format == null) {
            return null;
        }
        try {
            return JsonUtils.getJsonCodec()
                    .convertValue(format, new TypeReference<Map<String, Object>>() {});
        } catch (JsonException e) {
            return null;
        }
    }

    @Override
    public boolean supportsToolChoiceSpecific() {
        return true;
    }

    public boolean isStreaming() {
        return this.stream;
    }

    /**
     * Chat with the model using Ollama-specific options.
     * <p>
     * This method uses Ollama-specific options directly without conversion.
     *
     * @param messages The messages to send.
     * @param options The Ollama-specific options.
     * @return The chat response.
     */
    public ChatResponse chat(List<Msg> messages, OllamaOptions options) {
        return streamWithHttpClient(messages, null, null, options, false).blockLast();
    }

    /**
     * Chat with the model using default options.
     *
     * @param messages The messages to send.
     * @param options The generation options.
     * @return The chat response.
     */
    public ChatResponse chat(List<Msg> messages, GenerateOptions options) {
        return this.chat(messages, OllamaOptions.fromGenerateOptions(options));
    }

    @Override
    protected Flux<ChatResponse> doStream(
            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        boolean effectiveStream =
                options != null && options.getStream() != null ? options.getStream() : this.stream;
        return streamWithHttpClient(
                messages,
                tools,
                options != null ? options.getToolChoice() : null,
                OllamaOptions.fromGenerateOptions(options),
                effectiveStream);
    }

    /**
     * Shared logic for streaming and non-streaming requests.
     */
    private Flux<ChatResponse> streamWithHttpClient(
            List<Msg> messages,
            List<ToolSchema> tools,
            ToolChoice toolChoice,
            OllamaOptions options,
            boolean stream) {

        // Calculate merged options for ModelUtils.applyTimeoutAndRetry
        OllamaOptions mergedOptions = this.defaultOptions.merge(options);

        List<OllamaMessage> formattedMessages = formatter.format(messages);

        OllamaRequest request;
        if (formatter instanceof OllamaChatFormatter chatFormatter) {
            request =
                    chatFormatter.buildRequest(
                            modelName,
                            formattedMessages,
                            stream,
                            options,
                            defaultOptions,
                            tools,
                            toolChoice);
        } else if (formatter instanceof OllamaMultiAgentFormatter multiAgentFormatter) {
            request =
                    multiAgentFormatter.buildRequest(
                            modelName,
                            formattedMessages,
                            stream,
                            options,
                            defaultOptions,
                            tools,
                            toolChoice);
        } else {
            throw new IllegalStateException(
                    "Unsupported formatter type: " + formatter.getClass().getName());
        }

        Flux<ChatResponse> responseFlux;
        if (stream) {
            responseFlux =
                    Flux.defer(
                            () -> {
                                final String[] finalStableId = new String[1];

                                return httpClient.stream(request)
                                        .map(
                                                response -> {
                                                    ChatResponse parsedResponse =
                                                            formatter.parseResponse(
                                                                    response, Instant.now());

                                                    if (finalStableId[0] == null) {
                                                        finalStableId[0] = parsedResponse.getId();
                                                        return parsedResponse;
                                                    }

                                                    return parsedResponse.withId(finalStableId[0]);
                                                });
                            });
        } else {
            responseFlux =
                    Flux.defer(
                                    () -> {
                                        Instant startTime = Instant.now();
                                        try {
                                            OllamaResponse response = httpClient.chat(request);
                                            return Flux.just(
                                                    formatter.parseResponse(response, startTime));
                                        } catch (Exception e) {
                                            return Flux.error(e);
                                        }
                                    })
                            .subscribeOn(ModelSchedulers.requests());
        }

        return responseFlux.transform(
                flux ->
                        ModelUtils.applyTimeoutAndRetry(
                                flux,
                                mergedOptions.toGenerateOptions(),
                                defaultOptions.toGenerateOptions(),
                                modelName,
                                "ollama"));
    }

    public static class Builder {
        private String modelName;
        private String baseUrl;
        private OllamaOptions defaultOptions;
        private Formatter<OllamaMessage, OllamaResponse, OllamaRequest> formatter;
        private HttpTransport httpTransport;
        private ProxyConfig proxyConfig;
        private int contextWindowSize = -1;
        private boolean stream = true;
        private boolean nativeStructuredOutput = true;
        private boolean nativeStructuredOutputWithTools = false;

        public Builder modelName(String modelName) {
            this.modelName = modelName;
            return this;
        }

        public Builder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        /**
         * Sets whether streaming should be enabled.
         * <p>Default is {@code true}
         */
        public Builder stream(boolean stream) {
            this.stream = stream;
            return this;
        }

        public Builder defaultOptions(OllamaOptions defaultOptions) {
            this.defaultOptions = defaultOptions;
            return this;
        }

        public Builder formatter(
                Formatter<OllamaMessage, OllamaResponse, OllamaRequest> formatter) {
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
         *   <li>If neither is called: the default transport from {@link HttpTransportFactory}
         *       is used (no proxy).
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
         * Sets whether this model supports native structured output via Ollama's
         * {@code format} field.
         *
         * <p>Defaults to {@code true}. Set to {@code false} for endpoints that do not
         * support JSON Schema-constrained output; the agent will use the synthetic
         * {@code generate_response} tool instead.
         *
         * @param nativeStructuredOutput false to disable native structured output
         * @return this builder instance
         */
        public Builder nativeStructuredOutput(boolean nativeStructuredOutput) {
            this.nativeStructuredOutput = nativeStructuredOutput;
            return this;
        }

        /**
         * Sets whether this model handles native structured output alongside tool calling.
         *
         * <p>Defaults to {@code false} because Ollama does not document guaranteed behavior
         * for combining {@code format} and {@code tools}. Set to {@code true} for models and
         * endpoints where that combination has been verified.
         *
         * @param nativeStructuredOutputWithTools true to use native output with tools
         * @return this builder instance
         */
        public Builder nativeStructuredOutputWithTools(boolean nativeStructuredOutputWithTools) {
            this.nativeStructuredOutputWithTools = nativeStructuredOutputWithTools;
            return this;
        }

        public OllamaChatModel build() {
            OllamaOptions finalOptions =
                    defaultOptions != null
                            ? defaultOptions.copy()
                            : OllamaOptions.builder().build();

            ExecutionConfig mergedConfig =
                    ExecutionConfig.mergeConfigs(
                            finalOptions.getExecutionConfig(), ExecutionConfig.MODEL_DEFAULTS);

            finalOptions.setExecutionConfig(mergedConfig);

            HttpTransport transport = resolveTransport();

            OllamaChatModel model =
                    new OllamaChatModel(
                            modelName, baseUrl, finalOptions, formatter, transport, stream);
            model.setNativeStructuredOutput(nativeStructuredOutput);
            model.setNativeStructuredOutputWithTools(nativeStructuredOutputWithTools);
            if (contextWindowSize >= 0) {
                model.setContextWindowSize(contextWindowSize);
            }
            return model;
        }

        /**
         * Resolves the final HttpTransport to use.
         *
         * <p>If {@code httpTransport()} is set, it takes full precedence and
         * {@code proxyConfig} is ignored (with a warning logged). Otherwise,
         * if {@code proxy()} is set, a default transport with the proxy applied
         * is created. If neither is set, the factory default is used.
         *
         * @return the resolved HttpTransport
         */
        private HttpTransport resolveTransport() {
            if (httpTransport != null) {
                if (proxyConfig != null) {
                    log.warn(
                            "OllamaChatModel: both proxy() and httpTransport() are set. "
                                    + "httpTransport() takes precedence, proxy() is ignored. "
                                    + "To configure proxy, use one of the following:\n"
                                    + "  1. Simple: only call proxy() without httpTransport()\n"
                                    + "  2. Advanced: set proxy in HttpTransportConfig when "
                                    + "building a custom HttpTransport");
                }
                return httpTransport;
            }

            if (proxyConfig != null) {
                // Only proxy() called → use default transport with proxy
                var transport =
                        new ReactorNettyHttpTransport(
                                HttpTransportConfig.builder().proxy(proxyConfig).build());
                HttpTransportFactory.register(transport);
                return transport;
            }

            // Neither called → use factory default
            return HttpTransportFactory.getDefault();
        }
    }
}
