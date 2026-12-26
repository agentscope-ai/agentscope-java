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

import io.agentscope.core.embedding.EmbeddingResponse;
import java.time.Duration;

/**
 * Package-private boundary between {@link GeminiEmbedding} and the optional Google GenAI SDK.
 *
 * <p>Keeping all {@code com.google.genai.*} references behind this interface allows
 * {@link GeminiEmbedding} and sibling classes in {@code agentscope-extensions-rag-simple} to
 * load without {@code google-genai} on the classpath.
 */
interface GeminiEmbeddingClient extends AutoCloseable {

    /**
     * Generates an embedding for a single text input using the text API path.
     *
     * @param modelName Gemini embedding model name
     * @param text non-blank text to embed
     * @param config request options
     * @return embedding response containing vector and optional usage
     */
    EmbeddingResponse embedText(String modelName, String text, RequestConfig config);

    /**
     * Generates an embedding for a single text input wrapped as multimodal {@code Content}.
     *
     * @param modelName Gemini multimodal embedding model name
     * @param text non-blank text to embed
     * @param config request options
     * @return embedding response containing vector and optional usage
     */
    EmbeddingResponse embedMultimodalText(String modelName, String text, RequestConfig config);

    /**
     * Generates an embedding for a single inline binary media input wrapped as multimodal
     * {@code Content}.
     *
     * @param modelName Gemini multimodal embedding model name
     * @param data raw media bytes
     * @param mimeType normalized MIME type
     * @param config request options
     * @return embedding response containing vector and optional usage
     */
    EmbeddingResponse embedMultimodalBytes(
            String modelName, byte[] data, String mimeType, RequestConfig config);

    @Override
    void close();

    /**
     * Client construction parameters.
     */
    record ClientConfig(
            String apiKey,
            String baseUrl,
            String apiVersion,
            String project,
            String location,
            Boolean vertexAI,
            Duration timeout) {}

    /**
     * Per-request embedding options mapped onto {@code EmbedContentConfig}.
     */
    record RequestConfig(
            Integer outputDimensionality,
            String taskType,
            String title,
            Boolean autoTruncate,
            Boolean documentOcr,
            Boolean audioTrackExtraction,
            String apiVersion) {}

    /**
     * Factory for creating {@link GeminiEmbeddingClient} instances.
     */
    @FunctionalInterface
    interface Factory {
        GeminiEmbeddingClient create(ClientConfig config);
    }
}
