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
package io.agentscope.core.embedding.gemini;

import io.agentscope.core.embedding.EmbeddingCacheIdentity;
import io.agentscope.core.embedding.EmbeddingException;
import io.agentscope.core.embedding.EmbeddingModel;
import io.agentscope.core.embedding.EmbeddingResponse;
import io.agentscope.core.embedding.EmbeddingUtils;
import io.agentscope.core.message.AudioBlock;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Source;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.message.VideoBlock;
import io.agentscope.core.model.ExecutionConfig;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Google Gemini Embedding Model implementation using the optional {@code google-genai} Java SDK.
 *
 * <p>Handles both text-only and multimodal Gemini embedding models under a single class, routing
 * by model name:
 * <ul>
 *   <li><b>Text mode</b> (e.g., {@code gemini-embedding-001}): accepts {@link TextBlock} inputs
 *       and supports {@code taskType}, {@code title}, and configurable {@code outputDimensionality}
 *       ({@link #getDimensions()}).
 *   <li><b>Multimodal mode</b> (models starting with {@code gemini-embedding-2}): additionally
 *       accepts inline {@link ImageBlock}, {@link AudioBlock}, {@link VideoBlock}, and
 *       {@link DataBlock} ({@code image/*}, {@code audio/*}, {@code video/*},
 *       {@code application/pdf}) backed by {@link Base64Source}.
 * </ul>
 *
 * <p>Because {@code com.google.genai:google-genai} is declared as an optional dependency of
 * {@code agentscope-extensions-rag-simple}, callers must include it on their runtime classpath when
 * using this model.
 *
 * <p>Reuses one lazily initialized SDK client per model across concurrent calls and retries. Close
 * the model when it is no longer needed, after all in-flight embedding calls have completed.
 */
public class GeminiEmbedding implements EmbeddingModel, EmbeddingCacheIdentity, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(GeminiEmbedding.class);

    /** Default Gemini embedding model name. */
    public static final String DEFAULT_MODEL_NAME = "gemini-embedding-001";

    private static final String PROVIDER = "gemini";
    private static final String GOOGLE_GENAI_CLIENT_CLASS = "com.google.genai.Client";
    private static final String MISSING_SDK_MESSAGE =
            "Google GenAI SDK (com.google.genai:google-genai) is not on the classpath."
                    + " Add it as a dependency to use GeminiEmbedding.";
    private static final String MODELS_PREFIX = "models/";
    private static final String MULTIMODAL_MODEL_PREFIX = "gemini-embedding-2";
    private static final int UNSPECIFIED_DIMENSIONS = -1;
    private static final int MAX_INLINE_BYTES = 20 * 1024 * 1024;
    private static final String PDF_MIME_TYPE = "application/pdf";

    private final GeminiEmbeddingClient.ClientConfig clientConfig;
    private final String modelName;
    private final boolean multimodal;
    private final Integer dimensions;
    private final GeminiEmbeddingClient.RequestConfig requestConfig;
    private final ExecutionConfig defaultExecutionConfig;
    private final GeminiEmbeddingClient.Factory clientFactory;
    private final boolean defaultSdkFactory;

    // Guarded by this; SDK initialization and close must not race.
    private GeminiEmbeddingClient client;
    private volatile boolean closed;

    GeminiEmbedding(
            GeminiEmbeddingClient.ClientConfig clientConfig,
            String modelName,
            Integer dimensions,
            GeminiEmbeddingClient.RequestConfig requestConfig,
            ExecutionConfig defaultExecutionConfig,
            GeminiEmbeddingClient.Factory clientFactory) {
        this.clientConfig = Objects.requireNonNull(clientConfig, "clientConfig cannot be null");
        this.modelName = Objects.requireNonNull(modelName, "modelName cannot be null");
        this.multimodal = isMultimodalModel(modelName);
        this.dimensions = dimensions;
        this.requestConfig = Objects.requireNonNull(requestConfig, "requestConfig cannot be null");
        this.defaultExecutionConfig =
                EmbeddingUtils.ensureDefaultExecutionConfig(defaultExecutionConfig);
        this.defaultSdkFactory = (clientFactory == null);
        this.clientFactory =
                clientFactory != null ? clientFactory : GeminiEmbedding::createSdkClient;
    }

    /**
     * Creates a new builder for {@link GeminiEmbedding}.
     *
     * @return a new Builder instance
     */
    public static Builder builder() {
        return new Builder();
    }

    static boolean isMultimodalModel(String modelName) {
        if (modelName == null) {
            return false;
        }
        String normalized =
                modelName.startsWith(MODELS_PREFIX)
                        ? modelName.substring(MODELS_PREFIX.length())
                        : modelName;
        return normalized.startsWith(MULTIMODAL_MODEL_PREFIX);
    }

    private static GeminiEmbeddingClient createSdkClient(
            GeminiEmbeddingClient.ClientConfig config) {
        try {
            return new GoogleGenAiEmbeddingClient(config);
        } catch (NoClassDefFoundError e) {
            throw new EmbeddingException(MISSING_SDK_MESSAGE, e, null, PROVIDER);
        }
    }

    private static boolean isGoogleGenAiAvailable() {
        try {
            Class.forName(GOOGLE_GENAI_CLIENT_CLASS, false, GeminiEmbedding.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }

    @Override
    public Mono<EmbeddingResponse> embed(ContentBlock block) {
        if (block == null) {
            return Mono.error(
                    new EmbeddingException("ContentBlock cannot be null", modelName, PROVIDER));
        }

        PreparedInput prepared;
        try {
            prepared = prepareInput(block);
        } catch (EmbeddingException e) {
            return Mono.error(e);
        }

        Mono<EmbeddingResponse> embeddingMono =
                Mono.fromCallable(() -> executeEmbed(prepared))
                        .subscribeOn(Schedulers.boundedElastic())
                        .onErrorMap(
                                e -> {
                                    if (e instanceof EmbeddingException) {
                                        return e;
                                    }
                                    return new EmbeddingException(
                                            "Gemini embedding API call failed: " + e.getMessage(),
                                            e,
                                            modelName,
                                            PROVIDER);
                                });

        // Check at subscription time, outside retry, including Monos created before close().
        return Mono.defer(
                () -> {
                    // Never wait on SDK initialization on the subscribing thread.
                    if (closed) {
                        return Mono.error(
                                new EmbeddingException(
                                        "GeminiEmbedding is closed", modelName, PROVIDER));
                    }
                    if (defaultSdkFactory && !isGoogleGenAiAvailable()) {
                        return Mono.error(
                                new EmbeddingException(MISSING_SDK_MESSAGE, modelName, PROVIDER));
                    }
                    return EmbeddingUtils.applyTimeoutAndRetry(
                            embeddingMono, defaultExecutionConfig, modelName, PROVIDER, log);
                });
    }

    private EmbeddingResponse executeEmbed(PreparedInput input) {
        try {
            GeminiEmbeddingClient sdkClient = getClient();
            EmbeddingResponse response;
            if (!multimodal) {
                log.debug(
                        "Gemini text embedding call: model={}, text_length={}",
                        modelName,
                        input.text().length());
                response = sdkClient.embedText(modelName, input.text(), requestConfig);
            } else if (input.text() != null) {
                log.debug(
                        "Gemini multimodal text embedding call: model={}, text_length={}",
                        modelName,
                        input.text().length());
                response = sdkClient.embedMultimodalText(modelName, input.text(), requestConfig);
            } else {
                log.debug(
                        "Gemini multimodal media embedding call: model={}, mimeType={}, bytes={}",
                        modelName,
                        input.mimeType(),
                        input.data().length);
                response =
                        sdkClient.embedMultimodalBytes(
                                modelName, input.data(), input.mimeType(), requestConfig);
            }

            if (response == null || response.getEmbedding() == null) {
                throw new EmbeddingException(
                        "Empty response from Gemini embedding API", modelName, PROVIDER);
            }

            validateDimensions(response.getEmbedding());
            return response;
        } catch (EmbeddingException e) {
            throw e;
        } catch (NoClassDefFoundError e) {
            throw new EmbeddingException(MISSING_SDK_MESSAGE, e, modelName, PROVIDER);
        } catch (Exception e) {
            throw new EmbeddingException(
                    "Failed to generate embedding: " + e.getMessage(), e, modelName, PROVIDER);
        }
    }

    private PreparedInput prepareInput(ContentBlock block) {
        if (block instanceof TextBlock textBlock) {
            String text = textBlock.getText();
            if (text == null || text.trim().isEmpty()) {
                throw new EmbeddingException(
                        "TextBlock text cannot be null or empty", modelName, PROVIDER);
            }
            return PreparedInput.ofText(text);
        }

        if (!multimodal) {
            throw new EmbeddingException(
                    "Gemini text embedding model '"
                            + modelName
                            + "' only supports TextBlock, but got: "
                            + block.getClass().getSimpleName(),
                    modelName,
                    PROVIDER);
        }

        if (block instanceof ImageBlock imageBlock) {
            return prepareBinaryInput(imageBlock.getSource(), "image/", "ImageBlock");
        }
        if (block instanceof AudioBlock audioBlock) {
            return prepareBinaryInput(audioBlock.getSource(), "audio/", "AudioBlock");
        }
        if (block instanceof VideoBlock videoBlock) {
            return prepareBinaryInput(videoBlock.getSource(), "video/", "VideoBlock");
        }
        if (block instanceof DataBlock dataBlock) {
            return prepareDataBlockInput(dataBlock);
        }

        throw new EmbeddingException(
                "GeminiEmbedding ("
                        + modelName
                        + ") only supports TextBlock, ImageBlock, AudioBlock, VideoBlock,"
                        + " and DataBlock, but got: "
                        + block.getClass().getSimpleName(),
                modelName,
                PROVIDER);
    }

    private PreparedInput prepareBinaryInput(
            Source source, String requiredMimePrefix, String blockTypeName) {
        InlinePayload payload = decodeInlineSource(source, blockTypeName);
        if (!payload.mimeType().startsWith(requiredMimePrefix)) {
            throw new EmbeddingException(
                    blockTypeName
                            + " requires a "
                            + requiredMimePrefix
                            + "* MIME type, but got: "
                            + payload.mimeType(),
                    modelName,
                    PROVIDER);
        }
        return PreparedInput.ofBytes(payload.data(), payload.mimeType());
    }

    private PreparedInput prepareDataBlockInput(DataBlock dataBlock) {
        InlinePayload payload = decodeInlineSource(dataBlock.getSource(), "DataBlock");
        String mimeType = payload.mimeType();
        if (!isSupportedMultimodalMimeType(mimeType)) {
            throw new EmbeddingException(
                    "Unsupported MIME type for Gemini multimodal embedding DataBlock: "
                            + mimeType
                            + " (supported: image/*, audio/*, video/*, application/pdf)",
                    modelName,
                    PROVIDER);
        }
        return PreparedInput.ofBytes(payload.data(), mimeType);
    }

    private InlinePayload decodeInlineSource(Source source, String blockTypeName) {
        if (source == null) {
            throw new EmbeddingException(
                    blockTypeName + " source cannot be null", modelName, PROVIDER);
        }
        if (source instanceof URLSource) {
            throw new EmbeddingException(
                    "Gemini embedding API requires inline data (Base64Source). URLSource is not"
                            + " directly supported for embedding.",
                    modelName,
                    PROVIDER);
        }
        if (!(source instanceof Base64Source base64Source)) {
            throw new EmbeddingException(
                    "Unsupported source type for "
                            + blockTypeName
                            + ": "
                            + source.getClass().getSimpleName()
                            + " (expected Base64Source)",
                    modelName,
                    PROVIDER);
        }

        String rawMimeType = base64Source.getMediaType();
        String mimeType = normalizeMimeType(rawMimeType);
        if (mimeType == null || mimeType.isEmpty()) {
            throw new EmbeddingException(
                    blockTypeName + " Base64Source mediaType cannot be null or blank",
                    modelName,
                    PROVIDER);
        }

        String base64Data = base64Source.getData();
        if (base64Data == null || base64Data.isBlank()) {
            throw new EmbeddingException(
                    blockTypeName + " Base64Source data cannot be null or blank",
                    modelName,
                    PROVIDER);
        }

        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(base64Data);
        } catch (IllegalArgumentException e) {
            throw new EmbeddingException(
                    "Invalid Base64 data in " + blockTypeName + ": " + e.getMessage(),
                    e,
                    modelName,
                    PROVIDER);
        }

        if (bytes.length == 0) {
            throw new EmbeddingException(
                    blockTypeName + " decoded data cannot be empty", modelName, PROVIDER);
        }
        if (bytes.length > MAX_INLINE_BYTES) {
            throw new EmbeddingException(
                    blockTypeName
                            + " inline payload exceeds Gemini 20 MiB limit: "
                            + bytes.length
                            + " bytes",
                    modelName,
                    PROVIDER);
        }

        return new InlinePayload(bytes, mimeType);
    }

    private static String normalizeMimeType(String mimeType) {
        if (mimeType == null) {
            return null;
        }
        int semicolon = mimeType.indexOf(';');
        String base = semicolon >= 0 ? mimeType.substring(0, semicolon) : mimeType;
        return base.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean isSupportedMultimodalMimeType(String mimeType) {
        return mimeType.startsWith("image/")
                || mimeType.startsWith("audio/")
                || mimeType.startsWith("video/")
                || PDF_MIME_TYPE.equals(mimeType);
    }

    private void validateDimensions(double[] embedding) {
        if (dimensions != null && embedding.length != dimensions) {
            log.warn(
                    "Embedding dimension mismatch: expected={}, actual={}",
                    dimensions,
                    embedding.length);
        }
    }

    private synchronized GeminiEmbeddingClient getClient() {
        if (closed) {
            throw new EmbeddingException("GeminiEmbedding is closed", modelName, PROVIDER);
        }
        if (client == null) {
            try {
                client = clientFactory.create(clientConfig);
            } catch (EmbeddingException e) {
                if (e.getModelName() == null) {
                    throw new EmbeddingException(e.getMessage(), e.getCause(), modelName, PROVIDER);
                }
                throw e;
            }
        }
        return client;
    }

    /**
     * Closes this model and its underlying Google GenAI SDK client. Repeated calls have no effect.
     *
     * <p>Wait for in-flight embedding operations to finish before closing. Closing an unused model
     * does not initialize a client. Subsequent embedding subscriptions fail with an
     * {@link EmbeddingException} without entering the configured retry pipeline, including Monos
     * created before close and subscribed afterward.
     */
    @Override
    public synchronized void close() {
        if (!closed) {
            closed = true;
            if (client != null) {
                client.close();
            }
        }
    }

    @Override
    public Map<String, ?> cacheParameters() {
        return cacheParameters(System.getenv());
    }

    Map<String, ?> cacheParameters(Map<String, String> env) {
        Map<String, Object> parameters = new HashMap<>();
        boolean vertex = resolveVertexAI(env);
        parameters.put("vertexAI", vertex);
        String endpoint =
                configuredOrDefault(
                        clientConfig.baseUrl(),
                        env.get(vertex ? "GOOGLE_VERTEX_BASE_URL" : "GOOGLE_GEMINI_BASE_URL"));
        if (endpoint != null && !endpoint.isBlank()) {
            parameters.putAll(EmbeddingCacheIdentity.forEndpoint(endpoint));
        }
        if (vertex) {
            addVertexIdentity(parameters, env);
        }
        parameters.put(
                "apiVersion",
                configuredOrDefault(
                        clientConfig.apiVersion(), env.get("GOOGLE_GENAI_API_VERSION")));
        parameters.put("taskType", requestConfig.taskType());
        parameters.put("title", requestConfig.title());
        parameters.put("autoTruncate", requestConfig.autoTruncate());
        parameters.put("documentOcr", requestConfig.documentOcr());
        parameters.put("audioTrackExtraction", requestConfig.audioTrackExtraction());
        return parameters;
    }

    private boolean resolveVertexAI(Map<String, String> env) {
        if (clientConfig.vertexAI() != null) {
            return clientConfig.vertexAI();
        }
        // The SDK gives the newer Enterprise flag precedence over the legacy Vertex flag.
        String enterprise = env.get("GOOGLE_GENAI_USE_ENTERPRISE");
        return Boolean.parseBoolean(
                enterprise == null || enterprise.isEmpty()
                        ? env.get("GOOGLE_GENAI_USE_VERTEXAI")
                        : enterprise);
    }

    private void addVertexIdentity(Map<String, Object> parameters, Map<String, String> env) {
        // An explicit Vertex API key takes precedence over an environment-only project.
        boolean hasKey = clientConfig.apiKey() != null && !clientConfig.apiKey().isEmpty();
        if (hasKey && clientConfig.project() == null && clientConfig.location() == null) {
            parameters.put("vertexApiKeyRoute", true);
            return;
        }
        // With an explicit proxy the SDK omits the project path unless both fields are set.
        if (!hasKey
                && clientConfig.baseUrl() != null
                && !clientConfig.baseUrl().isBlank()
                && (clientConfig.project() == null || clientConfig.location() == null)) {
            return;
        }
        parameters.put(
                "project",
                configuredOrDefault(clientConfig.project(), env.get("GOOGLE_CLOUD_PROJECT")));
        parameters.put(
                "location",
                configuredOrDefault(clientConfig.location(), env.get("GOOGLE_CLOUD_LOCATION")));
    }

    private static String configuredOrDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    @Override
    public String getModelName() {
        return modelName;
    }

    /**
     * Gets the configured output embedding vector dimension ({@code outputDimensionality}), or
     * {@code -1} when left unspecified so Gemini returns the model's native dimension.
     *
     * @return the configured positive dimension, or {@code -1} when unspecified
     */
    @Override
    public int getDimensions() {
        return dimensions != null ? dimensions : UNSPECIFIED_DIMENSIONS;
    }

    /**
     * Indicates whether this model instance uses the Gemini multimodal embedding path
     * ({@code gemini-embedding-2*}).
     *
     * @return {@code true} for multimodal models, {@code false} for text-only models
     */
    public boolean isMultimodal() {
        return multimodal;
    }

    private record PreparedInput(String text, byte[] data, String mimeType) {
        static PreparedInput ofText(String text) {
            return new PreparedInput(text, null, null);
        }

        static PreparedInput ofBytes(byte[] data, String mimeType) {
            return new PreparedInput(null, data, mimeType);
        }
    }

    private record InlinePayload(byte[] data, String mimeType) {}

    /**
     * Builder for {@link GeminiEmbedding}.
     */
    public static class Builder {

        private String apiKey;
        private String baseUrl;
        private String apiVersion;
        private String project;
        private String location;
        private Boolean vertexAI;
        private String modelName = DEFAULT_MODEL_NAME;
        private Integer dimensions;
        private String taskType;
        private String title;
        private Boolean autoTruncate;
        private Boolean documentOcr;
        private Boolean audioTrackExtraction;
        private ExecutionConfig defaultExecutionConfig;
        private GeminiEmbeddingClient.Factory clientFactory;

        /**
         * Sets the API key for Gemini Developer API authentication.
         *
         * @param apiKey the API key
         * @return this builder instance
         */
        public Builder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        /**
         * Sets a custom base URL for the Gemini API.
         *
         * @param baseUrl custom base URL (null for SDK default)
         * @return this builder instance
         */
        public Builder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        /**
         * Sets an explicit Gemini API version (e.g., {@code "v1beta"} or {@code "v1"}).
         *
         * <p>When unset on the Gemini Developer API and {@code GOOGLE_GENAI_API_VERSION} is not
         * set, defaults to {@code "v1beta"}.
         *
         * @param apiVersion API version string (null for default)
         * @return this builder instance
         */
        public Builder apiVersion(String apiVersion) {
            this.apiVersion = apiVersion;
            return this;
        }

        /**
         * Sets the Google Cloud project ID for Vertex AI embeddings.
         *
         * @param project Google Cloud project ID
         * @return this builder instance
         */
        public Builder project(String project) {
            this.project = project;
            return this;
        }

        /**
         * Sets the Google Cloud location (e.g., {@code "us-central1"}) for Vertex AI embeddings.
         *
         * @param location Google Cloud location
         * @return this builder instance
         */
        public Builder location(String location) {
            this.location = location;
            return this;
        }

        /**
         * Controls whether to use Vertex AI endpoints instead of the Gemini Developer API.
         *
         * @param vertexAI {@code true} for Vertex AI, {@code false} for Developer API, or
         *     {@code null} for SDK auto-detection
         * @return this builder instance
         */
        public Builder vertexAI(Boolean vertexAI) {
            this.vertexAI = vertexAI;
            return this;
        }

        /**
         * Sets the Gemini embedding model name (e.g., {@code "gemini-embedding-001"} or
         * {@code "gemini-embedding-2"}). Defaults to {@value #DEFAULT_MODEL_NAME}.
         *
         * @param modelName the model name
         * @return this builder instance
         */
        public Builder modelName(String modelName) {
            this.modelName = modelName;
            return this;
        }

        /**
         * Sets the desired output embedding vector dimension ({@code outputDimensionality}).
         *
         * <p>Leave unset (or {@code null}) to omit {@code outputDimensionality} from the request
         * and let Gemini return the model's native dimension.
         *
         * @param dimensions positive dimension value, or {@code null} to use the model default
         * @return this builder instance
         */
        public Builder dimensions(Integer dimensions) {
            this.dimensions = dimensions;
            return this;
        }

        /**
         * Alias for {@link #dimensions(Integer)} using Gemini's {@code outputDimensionality}
         * parameter name.
         *
         * @param outputDimensionality positive dimension value, or {@code null} to use the model
         *     default
         * @return this builder instance
         */
        public Builder outputDimensionality(Integer outputDimensionality) {
            return dimensions(outputDimensionality);
        }

        /**
         * Sets the Gemini embedding task type (e.g., {@code "RETRIEVAL_DOCUMENT"},
         * {@code "RETRIEVAL_QUERY"}, {@code "SEMANTIC_SIMILARITY"}).
         *
         * @param taskType task type string (null to omit)
         * @return this builder instance
         */
        public Builder taskType(String taskType) {
            this.taskType = taskType;
            return this;
        }

        /**
         * Sets an optional document title (used together with {@code taskType =
         * "RETRIEVAL_DOCUMENT"}).
         *
         * @param title optional document title (null to omit)
         * @return this builder instance
         */
        public Builder title(String title) {
            this.title = title;
            return this;
        }

        /**
         * Controls whether Gemini silently truncates inputs that exceed the model token limit.
         *
         * @param autoTruncate {@code true}/{@code false}, or {@code null} to omit
         * @return this builder instance
         */
        public Builder autoTruncate(Boolean autoTruncate) {
            this.autoTruncate = autoTruncate;
            return this;
        }

        /**
         * Enables or disables OCR for supported multimodal document inputs.
         *
         * @param documentOcr {@code true}/{@code false}, or {@code null} to omit
         * @return this builder instance
         */
        public Builder documentOcr(Boolean documentOcr) {
            this.documentOcr = documentOcr;
            return this;
        }

        /**
         * Enables or disables audio track extraction for supported multimodal video inputs.
         *
         * @param audioTrackExtraction {@code true}/{@code false}, or {@code null} to omit
         * @return this builder instance
         */
        public Builder audioTrackExtraction(Boolean audioTrackExtraction) {
            this.audioTrackExtraction = audioTrackExtraction;
            return this;
        }

        /**
         * Sets the default execution configuration for timeout and retry behavior.
         *
         * @param config the execution config (null for defaults)
         * @return this builder instance
         */
        public Builder executionConfig(ExecutionConfig config) {
            this.defaultExecutionConfig = config;
            return this;
        }

        Builder clientFactory(GeminiEmbeddingClient.Factory clientFactory) {
            this.clientFactory = clientFactory;
            return this;
        }

        /**
         * Builds the configured {@link GeminiEmbedding} instance.
         *
         * @return configured {@link GeminiEmbedding}
         * @throws IllegalStateException if required parameters are missing or invalid
         */
        public GeminiEmbedding build() {
            if (modelName == null || modelName.isBlank()) {
                throw new IllegalStateException(
                        "modelName is required and cannot be null or empty");
            }
            if (project != null && project.isBlank()) {
                throw new IllegalStateException("project cannot be blank");
            }
            if (location != null && location.isBlank()) {
                throw new IllegalStateException("location cannot be blank");
            }
            boolean vertexMode =
                    Boolean.TRUE.equals(vertexAI)
                            || (vertexAI == null && (project != null || location != null));
            if (!vertexMode && (apiKey == null || apiKey.isBlank())) {
                throw new IllegalStateException(
                        "apiKey is required for Gemini Developer API when Vertex AI is not"
                                + " configured");
            }
            if (dimensions != null && dimensions <= 0) {
                throw new IllegalStateException("dimensions must be positive, got: " + dimensions);
            }
            if (taskType != null && taskType.isBlank()) {
                throw new IllegalStateException("taskType cannot be blank");
            }

            Boolean effectiveVertexAI = vertexMode ? Boolean.TRUE : vertexAI;
            ExecutionConfig effectiveConfig =
                    EmbeddingUtils.ensureDefaultExecutionConfig(defaultExecutionConfig);
            GeminiEmbeddingClient.ClientConfig clientConfig =
                    new GeminiEmbeddingClient.ClientConfig(
                            apiKey,
                            baseUrl,
                            apiVersion,
                            project,
                            location,
                            effectiveVertexAI,
                            effectiveConfig.getTimeout());
            GeminiEmbeddingClient.RequestConfig requestConfig =
                    new GeminiEmbeddingClient.RequestConfig(
                            dimensions,
                            taskType,
                            title,
                            autoTruncate,
                            documentOcr,
                            audioTrackExtraction,
                            apiVersion);

            return new GeminiEmbedding(
                    clientConfig,
                    modelName,
                    dimensions,
                    requestConfig,
                    effectiveConfig,
                    clientFactory);
        }
    }
}
