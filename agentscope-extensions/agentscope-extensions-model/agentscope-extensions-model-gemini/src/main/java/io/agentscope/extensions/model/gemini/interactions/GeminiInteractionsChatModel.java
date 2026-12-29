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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.genai.Client;
import com.google.genai.errors.GenAiIOException;
import com.google.genai.gaos.models.interactions.CreateModelInteraction;
import com.google.genai.gaos.models.interactions.Interaction;
import com.google.genai.gaos.models.operations.CreateInteractionRequest;
import com.google.genai.gaos.models.operations.CreateInteractionResponse;
import com.google.genai.types.ClientOptions;
import com.google.genai.types.HttpOptions;
import io.agentscope.core.message.Msg;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ModelContextWindows;
import io.agentscope.core.model.ModelHttpException;
import io.agentscope.core.model.ModelSchedulers;
import io.agentscope.core.model.ModelUtils;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.model.transport.ProxyConfig;
import io.agentscope.extensions.model.gemini.GeminiClientFactory;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;

/**
 * Stateless Gemini Interactions API {@link ChatModelBase} implementation using {@code google-genai}
 * {@code Client.interactions}. Every request hardcodes {@code store=false} and {@code
 * automaticContinuation=false}, sending full formatted history per turn.
 */
public class GeminiInteractionsChatModel extends ChatModelBase implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(GeminiInteractionsChatModel.class);

    private final String apiKey;
    private final String baseUrl;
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
    private final InteractionsMultiAgentFormatter multiAgentFormatter;
    private final Function<CreateInteractionRequest, CreateInteractionResponse> interactionExecutor;

    private GeminiInteractionsChatModel(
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
            InteractionsMultiAgentFormatter multiAgentFormatter) {
        this.apiKey = apiKey;
        this.baseUrl = baseUrl;
        this.modelName = Objects.requireNonNull(modelName, "modelName must not be null");
        this.streamEnabled = streamEnabled;
        this.project = project;
        this.location = location;
        this.vertexAI = vertexAI;
        this.httpOptions = GeminiClientFactory.resolveHttpOptions(baseUrl, httpOptions);
        this.credentials = credentials;
        this.clientOptions = clientOptions;
        this.client =
                GeminiClientFactory.createClient(
                        apiKey,
                        project,
                        location,
                        vertexAI,
                        this.httpOptions,
                        credentials,
                        clientOptions);
        this.defaultOptions = ensureModuleDefaultOptions(defaultOptions);
        this.multiAgentFormatter = multiAgentFormatter;
        this.interactionExecutor = client.interactions::create;
        initCapabilities();
    }

    GeminiInteractionsChatModel(
            String apiKey,
            String baseUrl,
            String modelName,
            boolean streamEnabled,
            GenerateOptions defaultOptions,
            InteractionsMultiAgentFormatter multiAgentFormatter,
            Function<CreateInteractionRequest, CreateInteractionResponse> interactionExecutor) {
        this.apiKey = apiKey;
        this.baseUrl = baseUrl;
        this.modelName = Objects.requireNonNull(modelName, "modelName must not be null");
        this.streamEnabled = streamEnabled;
        this.project = null;
        this.location = null;
        this.vertexAI = null;
        this.httpOptions = null;
        this.credentials = null;
        this.clientOptions = null;
        this.client = null;
        this.defaultOptions = ensureModuleDefaultOptions(defaultOptions);
        this.multiAgentFormatter = multiAgentFormatter;
        this.interactionExecutor =
                Objects.requireNonNull(interactionExecutor, "interactionExecutor must not be null");
        initCapabilities();
    }

    private void initCapabilities() {
        setNativeStructuredOutput(true);
        setNativeStructuredOutputWithTools(true);
        setSupportsToolChoiceSpecific(true);
    }

    /** Creates a new builder for {@link GeminiInteractionsChatModel}. */
    public static Builder builder() {
        return new Builder();
    }

    @Override
    protected Flux<ChatResponse> doStream(
            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        return ModelUtils.applyTimeoutAndRetry(
                doStream0(messages, tools, options),
                options,
                defaultOptions,
                modelName,
                GeminiInteractionsConstants.PROVIDER_ID);
    }

    private Flux<ChatResponse> doStream0(
            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        return Flux.defer(
                        () -> {
                            Instant startTime = Instant.now();
                            GenerateOptions effective =
                                    GenerateOptions.mergeOptions(options, defaultOptions);
                            String effectiveModel =
                                    InteractionsRequestMapper.hasText(effective.getModelName())
                                            ? effective.getModelName()
                                            : modelName;
                            try {
                                CreateModelInteraction body =
                                        InteractionsRequestMapper.mapRequest(
                                                messages,
                                                tools,
                                                effective,
                                                modelName,
                                                apiKey,
                                                baseUrl,
                                                streamEnabled,
                                                multiAgentFormatter);
                                CreateInteractionRequest request =
                                        InteractionsRequestMapper.wrapStatelessRequest(body);
                                boolean stream =
                                        effective.getStream() != null
                                                ? effective.getStream()
                                                : streamEnabled;

                                if (stream) {
                                    return Flux.defer(
                                                    () -> {
                                                        CreateInteractionResponse response =
                                                                interactionExecutor.apply(request);
                                                        return InteractionsStreamingAssembler
                                                                .assemble(
                                                                        response.events(),
                                                                        startTime,
                                                                        effectiveModel);
                                                    })
                                            .onErrorMap(
                                                    err ->
                                                            InteractionsErrorTranslator.translate(
                                                                    err, effectiveModel))
                                            .subscribeOn(ModelSchedulers.streams())
                                            .publishOn(ModelSchedulers.responses(), 32);
                                } else {
                                    return Flux.defer(
                                                    () -> {
                                                        CreateInteractionResponse response =
                                                                interactionExecutor.apply(request);
                                                        Interaction interaction =
                                                                response.interaction().orElse(null);
                                                        return Flux.just(
                                                                InteractionsResponseParser.parse(
                                                                        interaction,
                                                                        startTime,
                                                                        effectiveModel));
                                                    })
                                            .onErrorMap(
                                                    err ->
                                                            InteractionsErrorTranslator.translate(
                                                                    err, effectiveModel))
                                            .subscribeOn(ModelSchedulers.requests())
                                            .publishOn(ModelSchedulers.responses(), 32);
                                }
                            } catch (Exception e) {
                                return Flux.error(
                                        InteractionsErrorTranslator.translate(e, effectiveModel));
                            }
                        })
                .subscribeOn(ModelSchedulers.requests());
    }

    /**
     * Default module-level retry predicate for Interactions API calls. Retries transient HTTP
     * errors (408, 409, 429, 5xx), transport/I/O errors, and timeouts while excluding client
     * validation errors, authentication failures, and SSE/JSON deserialization failures.
     *
     * @return retry predicate
     */
    static Predicate<Throwable> moduleRetryOn() {
        return error -> {
            if (error == null) {
                return false;
            }
            if (error instanceof GeminiInteractionsModelException ex) {
                return ex.isRetryable();
            }
            if (error instanceof ModelHttpException ex) {
                Integer status = ex.getStatusCode();
                if (status != null) {
                    return InteractionsErrorTranslator.isRetryableHttpStatus(status);
                }
                return ex.isRetryableHttpStatus();
            }
            Throwable current = error;
            while (current != null) {
                if (current instanceof JsonProcessingException
                        || current instanceof IllegalArgumentException) {
                    return false;
                }
                if (current instanceof GenAiIOException
                        || current instanceof IOException
                        || current instanceof TimeoutException) {
                    return true;
                }
                current = current.getCause();
            }
            return false;
        };
    }

    private static GenerateOptions ensureModuleDefaultOptions(GenerateOptions configuredDefaults) {
        GenerateOptions effective = ModelUtils.ensureDefaultExecutionConfig(configuredDefaults);
        ExecutionConfig executionConfig = effective.getExecutionConfig();
        if (executionConfig != null && executionConfig.getRetryOn() != null) {
            return effective;
        }

        ExecutionConfig moduleRetryConfig =
                ExecutionConfig.builder().retryOn(moduleRetryOn()).build();
        ExecutionConfig mergedExec =
                ExecutionConfig.mergeConfigs(moduleRetryConfig, executionConfig);
        return GenerateOptions.mergeOptions(
                GenerateOptions.builder().executionConfig(mergedExec).build(), effective);
    }

    @Override
    public String getModelName() {
        return modelName;
    }

    String getApiKey() {
        return apiKey;
    }

    String getBaseUrl() {
        return baseUrl;
    }

    boolean isStreamEnabled() {
        return streamEnabled;
    }

    String getProject() {
        return project;
    }

    String getLocation() {
        return location;
    }

    Boolean getVertexAI() {
        return vertexAI;
    }

    HttpOptions getHttpOptions() {
        return httpOptions;
    }

    GoogleCredentials getCredentials() {
        return credentials;
    }

    ClientOptions getClientOptions() {
        return clientOptions;
    }

    GenerateOptions getDefaultOptions() {
        return defaultOptions;
    }

    InteractionsMultiAgentFormatter getMultiAgentFormatter() {
        return multiAgentFormatter;
    }

    @Override
    public void close() {
        if (client != null) {
            try {
                client.close();
            } catch (Exception e) {
                log.warn("Error closing Gemini Interactions client: {}", e.getMessage());
            }
        }
    }

    /** Builder for {@link GeminiInteractionsChatModel}. */
    public static final class Builder {

        private String apiKey;
        private String baseUrl;
        private String modelName;
        private boolean streamEnabled = true;
        private String project;
        private String location;
        private Boolean vertexAI;
        private HttpOptions httpOptions;
        private GoogleCredentials credentials;
        private ClientOptions clientOptions;
        private ProxyConfig proxyConfig;
        private GenerateOptions defaultOptions;
        private InteractionsMultiAgentFormatter multiAgentFormatter;
        private int contextWindowSize = -1;

        private Builder() {}

        public Builder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        public Builder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        public Builder modelName(String modelName) {
            this.modelName = modelName;
            return this;
        }

        public Builder streamEnabled(boolean streamEnabled) {
            this.streamEnabled = streamEnabled;
            return this;
        }

        public Builder project(String project) {
            this.project = project;
            return this;
        }

        public Builder location(String location) {
            this.location = location;
            return this;
        }

        public Builder vertexAI(Boolean vertexAI) {
            this.vertexAI = vertexAI;
            return this;
        }

        public Builder httpOptions(HttpOptions httpOptions) {
            this.httpOptions = httpOptions;
            return this;
        }

        public Builder credentials(GoogleCredentials credentials) {
            this.credentials = credentials;
            return this;
        }

        public Builder clientOptions(ClientOptions clientOptions) {
            this.clientOptions = clientOptions;
            return this;
        }

        public Builder proxy(ProxyConfig proxyConfig) {
            this.proxyConfig = proxyConfig;
            return this;
        }

        public Builder defaultOptions(GenerateOptions defaultOptions) {
            this.defaultOptions = defaultOptions;
            return this;
        }

        public Builder formatter(InteractionsMultiAgentFormatter multiAgentFormatter) {
            this.multiAgentFormatter = multiAgentFormatter;
            return this;
        }

        public Builder contextWindowSize(int contextWindowSize) {
            this.contextWindowSize = contextWindowSize;
            return this;
        }

        /** Builds and returns a configured {@link GeminiInteractionsChatModel}. */
        public GeminiInteractionsChatModel build() {
            ClientOptions resolvedClientOptions =
                    GeminiClientFactory.resolveClientOptions(
                            proxyConfig, clientOptions, "GeminiInteractionsChatModel");
            GeminiInteractionsChatModel model =
                    new GeminiInteractionsChatModel(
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
                            defaultOptions,
                            multiAgentFormatter);
            model.setContextWindowSize(
                    contextWindowSize >= 0
                            ? contextWindowSize
                            : ModelContextWindows.resolve(modelName, ModelContextWindows.GEMINI));
            return model;
        }
    }
}
