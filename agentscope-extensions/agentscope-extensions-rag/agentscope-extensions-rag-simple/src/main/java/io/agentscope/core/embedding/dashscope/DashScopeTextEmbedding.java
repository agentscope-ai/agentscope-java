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
package io.agentscope.core.embedding.dashscope;

import com.alibaba.dashscope.embeddings.TextEmbedding;
import com.alibaba.dashscope.embeddings.TextEmbeddingParam;
import com.alibaba.dashscope.embeddings.TextEmbeddingResult;
import com.alibaba.dashscope.embeddings.TextEmbeddingResultItem;
import com.alibaba.dashscope.utils.Constants;
import io.agentscope.core.embedding.EmbeddingCacheIdentity;
import io.agentscope.core.embedding.EmbeddingException;
import io.agentscope.core.embedding.EmbeddingModel;
import io.agentscope.core.embedding.EmbeddingResponse;
import io.agentscope.core.embedding.EmbeddingUsage;
import io.agentscope.core.embedding.EmbeddingUtils;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ExecutionConfig;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * DashScope Text Embedding Model implementation.
 *
 * <p>This implementation provides access to DashScope's text embedding API, supporting both
 * single text embedding and batch embedding operations.
 *
 * <p>Supports only {@link TextBlock} content blocks. Other content block types will result in
 * an {@link EmbeddingException}.
 *
 * <p>Supports timeout and retry configuration through ExecutionConfig.
 */
public class DashScopeTextEmbedding implements EmbeddingModel, EmbeddingCacheIdentity {

    private static final Logger log = LoggerFactory.getLogger(DashScopeTextEmbedding.class);

    private final String apiKey;
    private final String modelName;
    private final int dimensions;
    private final ExecutionConfig defaultExecutionConfig;

    private final String baseUrl;

    /**
     * Creates a new DashScope text embedding model instance.
     *
     * @param apiKey the API key for DashScope authentication
     * @param modelName the model name (e.g., "text-embedding-v3")
     * @param dimensions the dimension of embedding vectors
     * @param defaultExecutionConfig default execution configuration for timeout and retry
     * @param baseUrl custom base URL for DashScope API (null for default)
     */
    public DashScopeTextEmbedding(
            String apiKey,
            String modelName,
            int dimensions,
            ExecutionConfig defaultExecutionConfig,
            String baseUrl) {
        this.apiKey = apiKey;
        this.modelName = modelName;
        this.dimensions = dimensions;
        this.defaultExecutionConfig =
                EmbeddingUtils.ensureDefaultExecutionConfig(defaultExecutionConfig);
        this.baseUrl = baseUrl;
    }

    /**
     * Creates a new builder for DashScopeTextEmbedding.
     *
     * @return a new Builder instance
     */
    public static Builder builder() {
        return new Builder();
    }

    @Override
    public Mono<EmbeddingResponse> embed(ContentBlock block) {
        if (block == null) {
            return Mono.error(
                    new EmbeddingException("ContentBlock cannot be null", modelName, "dashscope"));
        }

        if (!(block instanceof TextBlock textBlock)) {
            return Mono.error(
                    new EmbeddingException(
                            "DashScopeTextEmbedding only supports TextBlock, but got: "
                                    + block.getClass().getSimpleName(),
                            modelName,
                            "dashscope"));
        }

        String text = textBlock.getText();
        if (text == null || text.trim().isEmpty()) {
            return Mono.error(
                    new EmbeddingException(
                            "TextBlock text cannot be null or empty", modelName, "dashscope"));
        }

        Mono<EmbeddingResponse> embeddingMono =
                Mono.fromCallable(
                                () -> {
                                    try {
                                        Instant startTime = Instant.now();
                                        TextEmbedding embedding =
                                                baseUrl != null
                                                        ? new TextEmbedding(baseUrl)
                                                        : new TextEmbedding();
                                        TextEmbeddingParam param =
                                                TextEmbeddingParam.builder()
                                                        .apiKey(apiKey)
                                                        .model(modelName)
                                                        .dimension(dimensions)
                                                        .texts(List.of(text))
                                                        .build();

                                        log.debug(
                                                "DashScope embedding call: model={},"
                                                        + " text_length={}",
                                                modelName,
                                                text.length());

                                        TextEmbeddingResult result = embedding.call(param);

                                        if (result == null || result.getOutput() == null) {
                                            throw new EmbeddingException(
                                                    "Empty response from DashScope embedding API",
                                                    modelName,
                                                    "dashscope");
                                        }

                                        List<TextEmbeddingResultItem> embeddings =
                                                result.getOutput().getEmbeddings();
                                        if (embeddings == null
                                                || embeddings.isEmpty()
                                                || embeddings.get(0) == null) {
                                            throw new EmbeddingException(
                                                    "No embedding data in response",
                                                    modelName,
                                                    "dashscope");
                                        }

                                        List<Double> embeddingValues =
                                                embeddings.get(0).getEmbedding();
                                        if (embeddingValues == null || embeddingValues.isEmpty()) {
                                            throw new EmbeddingException(
                                                    "Empty embedding vector in response",
                                                    modelName,
                                                    "dashscope");
                                        }

                                        // Convert List<Double> to double[]
                                        double[] embeddingArray =
                                                EmbeddingUtils.convertDoubleListToArray(
                                                        embeddingValues);

                                        // Validate dimension
                                        if (embeddingArray.length != dimensions) {
                                            log.warn(
                                                    "Embedding dimension mismatch: expected={},"
                                                            + " actual={}",
                                                    dimensions,
                                                    embeddingArray.length);
                                        }

                                        EmbeddingUsage usage = extractUsage(result, startTime);
                                        return new EmbeddingResponse(embeddingArray, usage);
                                    } catch (EmbeddingException e) {
                                        throw e;
                                    } catch (Exception e) {
                                        throw new EmbeddingException(
                                                "Failed to generate embedding: " + e.getMessage(),
                                                e,
                                                modelName,
                                                "dashscope");
                                    }
                                })
                        .subscribeOn(Schedulers.boundedElastic())
                        .onErrorMap(
                                e -> {
                                    if (e instanceof EmbeddingException) {
                                        return e;
                                    }
                                    return new EmbeddingException(
                                            "DashScope embedding API call failed: "
                                                    + e.getMessage(),
                                            e,
                                            modelName,
                                            "dashscope");
                                });

        // Apply timeout and retry
        return EmbeddingUtils.applyTimeoutAndRetry(
                embeddingMono, defaultExecutionConfig, modelName, "dashscope", log);
    }

    /**
     * Extracts token usage from the DashScope text embedding result.
     *
     * <p>DashScope reports only {@code total_tokens} for text embeddings; since embedding
     * requests consume input tokens only, the same value is used for both fields.
     *
     * @param result the embedding result returned by the SDK
     * @return usage information, or null when the provider does not report usage
     */
    private static EmbeddingUsage extractUsage(TextEmbeddingResult result, Instant startTime) {
        if (result == null || result.getUsage() == null) {
            return null;
        }
        Integer totalTokens = result.getUsage().getTotalTokens();
        if (totalTokens == null) {
            return null;
        }
        double elapsedSeconds = Duration.between(startTime, Instant.now()).toMillis() / 1000.0;
        return EmbeddingUsage.builder()
                .inputTokens(totalTokens)
                .totalTokens(totalTokens)
                .time(elapsedSeconds)
                .build();
    }

    @Override
    public String getModelName() {
        return modelName;
    }

    @Override
    public int getDimensions() {
        return dimensions;
    }

    @Override
    public Map<String, String> cacheParameters() {
        String endpoint = baseUrl != null ? baseUrl : Constants.baseHttpApiUrl;
        return EmbeddingCacheIdentity.forEndpoint(endpoint);
    }

    /**
     * Builder for DashScopeTextEmbedding.
     */
    public static class Builder {
        private String apiKey;
        private String modelName;
        private int dimensions = 1024;
        private ExecutionConfig defaultExecutionConfig;
        private String baseUrl;

        /**
         * Sets the API key for DashScope authentication.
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
         * @param modelName the model name (e.g., "text-embedding-v3")
         * @return this builder instance
         */
        public Builder modelName(String modelName) {
            this.modelName = modelName;
            return this;
        }

        /**
         * Sets the dimension of embedding vectors.
         *
         * @param dimensions the dimension
         * @return this builder instance
         */
        public Builder dimensions(int dimensions) {
            this.dimensions = dimensions;
            return this;
        }

        /**
         * Sets the default execution configuration.
         *
         * @param config the execution config (null for defaults)
         * @return this builder instance
         */
        public Builder executionConfig(ExecutionConfig config) {
            this.defaultExecutionConfig = config;
            return this;
        }

        /**
         * Sets a custom base URL for DashScope API.
         *
         * @param baseUrl the base URL (null for default)
         * @return this builder instance
         */
        public Builder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        /**
         * Builds the DashScopeTextEmbedding instance.
         *
         * <p>This method validates required parameters and ensures that the defaultExecutionConfig
         * always has proper defaults applied using EmbeddingUtils.ensureDefaultExecutionConfig().
         *
         * @return configured DashScopeTextEmbedding instance
         * @throws IllegalStateException if required parameters are missing or invalid
         */
        public DashScopeTextEmbedding build() {
            // Validate required parameters
            if (apiKey == null || apiKey.isEmpty()) {
                throw new IllegalStateException("apiKey is required and cannot be null or empty");
            }
            if (modelName == null || modelName.isEmpty()) {
                throw new IllegalStateException(
                        "modelName is required and cannot be null or empty");
            }
            if (dimensions <= 0) {
                throw new IllegalStateException("dimensions must be positive, got: " + dimensions);
            }

            ExecutionConfig effectiveConfig =
                    EmbeddingUtils.ensureDefaultExecutionConfig(defaultExecutionConfig);

            return new DashScopeTextEmbedding(
                    apiKey, modelName, dimensions, effectiveConfig, baseUrl);
        }
    }
}
