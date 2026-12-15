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
package io.agentscope.core.embedding;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.TextBlock;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

/**
 * Opt-in cache for single-block embeddings. A miss preserves the original response and usage.
 * A hit returns only the cached vector and zero-cost usage. Cache I/O failures fall back to
 * normal embedding without retrying provider calls. The caller retains ownership of the model.
 */
public final class CachingEmbeddingModel implements EmbeddingModel {

    private static final Logger logger = LoggerFactory.getLogger(CachingEmbeddingModel.class);
    private static final ObjectMapper JSON =
            new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    private final EmbeddingModel delegate;
    private final EmbeddingCache cache;
    private final Map<String, Object> parameters;

    /**
     * Wraps a model with a cache and a snapshot of its vector-affecting configuration.
     *
     * @param delegate the model to call on a miss
     * @param cache the cache to use
     * @param parameters JSON values identifying the deployment and any vector-affecting settings
     *     beyond model name and dimensions. Use stable, non-secret identifiers. Do not include
     *     credentials, retry policies or timeouts.
     */
    public CachingEmbeddingModel(
            EmbeddingModel delegate, EmbeddingCache cache, Map<String, ?> parameters) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.cache = Objects.requireNonNull(cache, "cache");
        this.parameters =
                JSON.convertValue(
                        Objects.requireNonNull(parameters, "parameters"), new TypeReference<>() {});
    }

    @Override
    public Mono<EmbeddingResponse> embed(ContentBlock block) {
        return Mono.defer(
                () -> {
                    Optional<String> key = cacheKey(block);
                    if (key.isEmpty()) {
                        return delegate.embed(block);
                    }
                    return cache.retrieve(key.get())
                            .onErrorResume(IOException.class, CachingEmbeddingModel::skipCache)
                            .filter(this::isCacheable)
                            .map(vector -> new EmbeddingResponse(vector, EmbeddingUsage.CACHE_HIT))
                            .switchIfEmpty(Mono.defer(() -> embedAndStore(block, key.get())));
                });
    }

    private Mono<EmbeddingResponse> embedAndStore(ContentBlock block, String key) {
        return delegate.embed(block)
                .flatMap(
                        response -> {
                            double[] vector = response.getEmbedding();
                            if (!isCacheable(vector)) {
                                return Mono.just(response);
                            }
                            return cache.store(key, vector)
                                    .onErrorResume(
                                            IOException.class, CachingEmbeddingModel::skipCache)
                                    .thenReturn(response);
                        });
    }

    private boolean isCacheable(double[] vector) {
        if (vector == null || vector.length == 0) {
            return false;
        }
        int dimensions = getDimensions();
        return dimensions <= 0 || vector.length == dimensions;
    }

    private static <T> Mono<T> skipCache(IOException error) {
        logger.warn("Skipping embedding cache after an I/O failure", error);
        return Mono.empty();
    }

    /**
     * Computes the SHA-256 digest of the sorted UTF-8 JSON request identifier. The returned key
     * can be used with {@link EmbeddingCache#remove}. External references are passed through to
     * the model because the same URL can return different content over time.
     *
     * @param block the input to embed
     * @return the cache key for text or inline image/data content, empty for other inputs
     */
    public Optional<String> cacheKey(ContentBlock block) {
        Map<String, Object> content = new HashMap<>();
        if (block instanceof TextBlock text) {
            content.put("type", "text");
            content.put("text", text.getText());
        } else if (block instanceof ImageBlock image
                && image.getSource() instanceof Base64Source source) {
            content.put("type", "image");
            content.put("mediaType", source.getMediaType());
            content.put("data", source.getData());
            content.put("minPixels", image.getMinPixels());
            content.put("maxPixels", image.getMaxPixels());
        } else if (block instanceof DataBlock data
                && data.getSource() instanceof Base64Source source) {
            content.put("type", "data");
            content.put("mediaType", source.getMediaType());
            content.put("data", source.getData());
        } else {
            return Optional.empty();
        }

        Map<String, Object> identifier =
                Map.of(
                        "provider", delegate.getClass().getName(),
                        "model", getModelName(),
                        "dimensions", getDimensions(),
                        "parameters", parameters,
                        "block", content);
        try {
            byte[] json = JSON.writeValueAsBytes(identifier);
            return Optional.of(
                    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json)));
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Cannot generate embedding cache key", e);
        }
    }

    @Override
    public String getModelName() {
        return delegate.getModelName();
    }

    @Override
    public int getDimensions() {
        return delegate.getDimensions();
    }
}
