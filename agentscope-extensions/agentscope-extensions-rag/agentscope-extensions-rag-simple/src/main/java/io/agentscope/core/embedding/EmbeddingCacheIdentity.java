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

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Optional model configuration used by {@link CachingEmbeddingModel} in addition to the model
 * name, dimensions and caller-supplied parameters. Implementations do not perform cache I/O.
 */
public interface EmbeddingCacheIdentity {

    /**
     * Identifies the deployment or other model settings that affect the vector. The values must
     * be stable for equivalent requests and must not contain credentials.
     *
     * @return JSON-compatible parameters, separate from caller-supplied parameters
     */
    Map<String, ?> cacheParameters();

    /**
     * Identifies a service endpoint without exposing the URL in the returned parameters.
     *
     * @param endpoint effective endpoint used by the provider
     * @return a fingerprint that distinguishes deployments, including their routing paths
     */
    static Map<String, String> forEndpoint(String endpoint) {
        if (endpoint.endsWith("/") && !endpoint.contains("?") && !endpoint.contains("#")) {
            endpoint = endpoint.substring(0, endpoint.length() - 1);
        }
        return Map.of("endpoint", EmbeddingUtils.sha256(endpoint.getBytes(StandardCharsets.UTF_8)));
    }
}
