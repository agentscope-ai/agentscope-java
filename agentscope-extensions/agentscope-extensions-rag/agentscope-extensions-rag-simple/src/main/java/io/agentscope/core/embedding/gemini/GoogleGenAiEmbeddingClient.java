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

import com.google.genai.Client;
import com.google.genai.types.Content;
import com.google.genai.types.ContentEmbedding;
import com.google.genai.types.ContentEmbeddingStatistics;
import com.google.genai.types.EmbedContentConfig;
import com.google.genai.types.EmbedContentResponse;
import com.google.genai.types.HttpOptions;
import com.google.genai.types.HttpRetryOptions;
import com.google.genai.types.Part;
import com.google.genai.types.UsageMetadata;
import io.agentscope.core.embedding.EmbeddingException;
import io.agentscope.core.embedding.EmbeddingResponse;
import io.agentscope.core.embedding.EmbeddingUsage;
import io.agentscope.core.embedding.EmbeddingUtils;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * Default {@link GeminiEmbeddingClient} backed by the official {@code com.google.genai} SDK.
 */
final class GoogleGenAiEmbeddingClient implements GeminiEmbeddingClient {

    private static final String PROVIDER = "gemini";
    private static final String DEFAULT_DEVELOPER_API_VERSION = "v1beta";
    private static final String API_VERSION_ENV_VAR = "GOOGLE_GENAI_API_VERSION";

    private final Client client;
    private final Function<String, String> envLookup;

    GoogleGenAiEmbeddingClient(ClientConfig config) {
        this(buildSdkClient(config), System::getenv);
    }

    GoogleGenAiEmbeddingClient(Client client, Function<String, String> envLookup) {
        this.client = client;
        this.envLookup = envLookup;
    }

    static Client buildSdkClient(ClientConfig config) {
        Client.Builder builder = Client.builder();
        if (config.apiKey() != null && !config.apiKey().isEmpty()) {
            builder.apiKey(config.apiKey());
        }
        if (config.project() != null) {
            builder.project(config.project());
        }
        if (config.location() != null) {
            builder.location(config.location());
        }
        if (config.vertexAI() != null) {
            builder.vertexAI(config.vertexAI());
        }
        builder.httpOptions(buildClientHttpOptions(config));
        return builder.build();
    }

    /**
     * Disables internal SDK retries ({@code attempts = 1}) so {@code ExecutionConfig} via
     * {@code EmbeddingUtils.applyTimeoutAndRetry} is the single source of truth for retries.
     */
    private static HttpOptions buildClientHttpOptions(ClientConfig config) {
        HttpOptions.Builder builder =
                HttpOptions.builder().retryOptions(HttpRetryOptions.builder().attempts(1).build());
        // Reactor cancellation alone does not interrupt a stalled socket read.
        if (config.timeout() != null) {
            long millis = config.timeout().toMillis();
            builder.timeout((int) Math.max(1, Math.min(millis, Integer.MAX_VALUE)));
        }
        String baseUrl = config.baseUrl();
        String apiVersion = config.apiVersion();
        if (baseUrl != null && !baseUrl.isBlank()) {
            builder.baseUrl(baseUrl);
        }
        if (apiVersion != null && !apiVersion.isBlank()) {
            builder.apiVersion(apiVersion);
        }
        return builder.build();
    }

    @Override
    public EmbeddingResponse embedText(String modelName, String text, RequestConfig config) {
        Instant startTime = Instant.now();
        EmbedContentConfig sdkConfig = buildEmbedContentConfig(config);
        EmbedContentResponse response = client.models.embedContent(modelName, text, sdkConfig);
        return parseResponse(modelName, response, startTime);
    }

    @Override
    public EmbeddingResponse embedMultimodalText(
            String modelName, String text, RequestConfig config) {
        Instant startTime = Instant.now();
        Content content = Content.fromParts(Part.fromText(text));
        EmbedContentConfig sdkConfig = buildEmbedContentConfig(config);
        EmbedContentResponse response = client.models.embedContent(modelName, content, sdkConfig);
        return parseResponse(modelName, response, startTime);
    }

    @Override
    public EmbeddingResponse embedMultimodalBytes(
            String modelName, byte[] data, String mimeType, RequestConfig config) {
        Instant startTime = Instant.now();
        Content content = Content.fromParts(Part.fromBytes(data, mimeType));
        EmbedContentConfig sdkConfig = buildEmbedContentConfig(config);
        EmbedContentResponse response = client.models.embedContent(modelName, content, sdkConfig);
        return parseResponse(modelName, response, startTime);
    }

    @Override
    public void close() {
        client.close();
    }

    EmbedContentConfig buildEmbedContentConfig(RequestConfig config) {
        EmbedContentConfig.Builder builder = EmbedContentConfig.builder();
        if (config.outputDimensionality() != null) {
            builder.outputDimensionality(config.outputDimensionality());
        }
        if (config.taskType() != null) {
            builder.taskType(config.taskType());
        }
        if (config.title() != null) {
            builder.title(config.title());
        }
        if (config.autoTruncate() != null) {
            builder.autoTruncate(config.autoTruncate());
        }
        if (config.documentOcr() != null) {
            builder.documentOcr(config.documentOcr());
        }
        if (config.audioTrackExtraction() != null) {
            builder.audioTrackExtraction(config.audioTrackExtraction());
        }
        applyDefaultApiVersion(builder, config.apiVersion());
        return builder.build();
    }

    /**
     * Keeps Gemini Developer API calls on {@code v1beta} unless Vertex AI or an explicit API
     * version is configured, matching the Python Gemini embedding provider.
     */
    private void applyDefaultApiVersion(EmbedContentConfig.Builder builder, String apiVersion) {
        if (client.vertexAI()) {
            return;
        }
        if (apiVersion != null && !apiVersion.isBlank()) {
            return;
        }
        String envApiVersion = envLookup.apply(API_VERSION_ENV_VAR);
        if (envApiVersion != null && !envApiVersion.isBlank()) {
            return;
        }
        builder.httpOptions(
                HttpOptions.builder().apiVersion(DEFAULT_DEVELOPER_API_VERSION).build());
    }

    static EmbeddingResponse parseResponse(
            String modelName, EmbedContentResponse response, Instant startTime) {
        if (response == null) {
            throw new EmbeddingException(
                    "Empty response from Gemini embedding API", modelName, PROVIDER);
        }

        List<ContentEmbedding> embeddings = response.embeddings().orElse(null);
        if (embeddings == null || embeddings.isEmpty() || embeddings.get(0) == null) {
            throw new EmbeddingException("No embedding data in response", modelName, PROVIDER);
        }

        ContentEmbedding firstEmbedding = embeddings.get(0);
        List<Float> values = firstEmbedding.values().orElse(null);
        if (values == null || values.isEmpty()) {
            throw new EmbeddingException("Empty embedding vector in response", modelName, PROVIDER);
        }

        double[] vector = EmbeddingUtils.convertFloatListToDoubleArray(values);
        EmbeddingUsage usage = extractUsage(response, firstEmbedding, startTime);
        return new EmbeddingResponse(vector, usage);
    }

    /**
     * Extracts token usage from either {@link EmbedContentResponse#usageMetadata()} or Vertex AI
     * {@link ContentEmbeddingStatistics#tokenCount()}.
     *
     * <p>Returns {@code null} when the response reports no token counts, matching sibling
     * embedding providers.
     */
    static EmbeddingUsage extractUsage(
            EmbedContentResponse response, ContentEmbedding firstEmbedding, Instant startTime) {
        if (response == null) {
            return null;
        }

        Optional<UsageMetadata> usageMetadata = response.usageMetadata();
        if (usageMetadata.isPresent()) {
            UsageMetadata metadata = usageMetadata.get();
            Optional<Integer> promptTokens = metadata.promptTokenCount();
            Optional<Integer> totalTokens = metadata.totalTokenCount();
            if (promptTokens.isPresent() || totalTokens.isPresent()) {
                int input = promptTokens.orElseGet(totalTokens::get);
                int total = totalTokens.orElseGet(promptTokens::get);
                return buildUsage(input, total, startTime);
            }
        }

        if (firstEmbedding != null) {
            Optional<Float> tokenCount =
                    firstEmbedding.statistics().flatMap(ContentEmbeddingStatistics::tokenCount);
            if (tokenCount.isPresent()) {
                int tokens = Math.round(tokenCount.get());
                return buildUsage(tokens, tokens, startTime);
            }
        }

        return null;
    }

    private static EmbeddingUsage buildUsage(int inputTokens, int totalTokens, Instant startTime) {
        double elapsedSeconds = Duration.between(startTime, Instant.now()).toMillis() / 1000.0;
        return EmbeddingUsage.builder()
                .inputTokens(inputTokens)
                .totalTokens(totalTokens)
                .time(elapsedSeconds)
                .build();
    }
}
