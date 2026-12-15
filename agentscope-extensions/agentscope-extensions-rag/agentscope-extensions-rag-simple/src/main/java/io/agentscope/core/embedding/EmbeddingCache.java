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

import reactor.core.publisher.Mono;

/**
 * Stores embedding vectors by the SHA-256 keys produced by {@link CachingEmbeddingModel#cacheKey}.
 * Implementations must keep blocking I/O off the calling thread. Only vectors are cached, never
 * provider usage or credentials.
 */
public interface EmbeddingCache {

    /**
     * Stores or replaces a vector, subject to the cache's capacity limits.
     *
     * @param key the lowercase hexadecimal SHA-256 key
     * @param embedding the vector to store
     * @return completion of the write or skip
     */
    Mono<Void> store(String key, double[] embedding);

    /**
     * Looks up a vector and refreshes its recency on a hit.
     *
     * @param key the lowercase hexadecimal SHA-256 key
     * @return an independent vector, or an empty Mono on a miss
     */
    Mono<double[]> retrieve(String key);

    /**
     * Removes a cached vector if present.
     *
     * @param key the lowercase hexadecimal SHA-256 key
     * @return completion of the removal
     */
    Mono<Void> remove(String key);

    /**
     * Removes all vectors managed by this cache.
     *
     * @return completion of the operation
     */
    Mono<Void> clear();
}
