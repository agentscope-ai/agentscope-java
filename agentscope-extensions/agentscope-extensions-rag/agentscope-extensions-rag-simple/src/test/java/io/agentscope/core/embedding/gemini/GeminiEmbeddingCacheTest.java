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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.embedding.CachingEmbeddingModel;
import io.agentscope.core.embedding.EmbeddingResponse;
import io.agentscope.core.embedding.FileEmbeddingCache;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.TextBlock;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("unit")
class GeminiEmbeddingCacheTest {

    private static final TextBlock TEXT = TextBlock.builder().text("hello").build();
    @TempDir Path directory;

    private EmbeddingResponse embed(GeminiEmbeddingModel model, ContentBlock block) {
        return new CachingEmbeddingModel(model, new FileEmbeddingCache(directory, 100, 1), Map.of())
                .embed(block)
                .block(Duration.ofSeconds(10));
    }

    @Test
    void reusesDiskEntryAcrossClientsWithoutReplayingUsageOrSendingAnotherRequest()
            throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(
                    new MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setBody(
                                    """
                                    {"embeddings":[{"values":[1,2]}],"usageMetadata":{"totalTokenCount":6,"promptTokenCount":6}}
                                    """));
            server.start();
            String url = server.url("/private-route/").toString();
            try (var first =
                            GeminiEmbeddingModel.builder()
                                    .apiKey("first-key")
                                    .baseUrl(url)
                                    .build();
                    var second =
                            GeminiEmbeddingModel.builder()
                                    .apiKey("rotated-key")
                                    .baseUrl(url)
                                    .build()) {
                assertFalse(first.cacheParameters().toString().contains("first-key"));
                assertFalse(first.cacheParameters().toString().contains("private-route"));
                EmbeddingResponse miss = embed(first, TEXT);
                assertFalse(miss.isCacheHit());
                assertEquals(6, miss.getUsage().getTotalTokens());
                EmbeddingResponse hit = embed(second, TEXT);
                assertTrue(hit.isCacheHit());
                assertEquals(0, hit.getUsage().getTotalTokens());
                assertArrayEquals(miss.getEmbedding(), hit.getEmbedding());
                assertEquals(1, server.getRequestCount());
            }
        }
    }

    @Test
    void isolatesDeploymentsVersionsDimensionsAndTextOptions() {
        var client = mock(GeminiEmbeddingClient.class);
        when(client.embedText(any(), any(), any()))
                .thenReturn(new EmbeddingResponse(new double[] {1, 2}, null));
        var builder =
                GeminiEmbeddingModel.builder()
                        .apiKey("test-key")
                        .baseUrl("https://example.test/a")
                        .apiVersion("v1beta")
                        .vertexAI(false)
                        .clientFactory(config -> client);
        assertMiss(builder, TEXT);
        assertMiss(builder.baseUrl("https://example.test/b"), TEXT);
        assertMiss(builder.apiVersion("v1"), TEXT);
        assertMiss(builder.dimensions(2), TEXT);
        assertMiss(builder.taskType("RETRIEVAL_QUERY"), TEXT);
        assertMiss(builder.taskType("RETRIEVAL_DOCUMENT"), TEXT);
        assertMiss(builder.title("title"), TEXT);
        assertMiss(builder.autoTruncate(false), TEXT);
        assertMiss(builder.vertexAI(true), TEXT);
        builder.project("project-a").location("us-central1");
        assertMiss(builder, TEXT);
        assertMiss(builder.project("project-b"), TEXT);
        assertMiss(builder.location("asia-east1"), TEXT);
        assertMiss(builder.location("europe-west1"), TEXT);
        verify(client, times(13)).embedText(any(), any(), any());
    }

    @Test
    void separatesVertexKeyRoutingFromProjectRoutingButAllowsKeyRotation() {
        var client = mock(GeminiEmbeddingClient.class);
        when(client.embedText(any(), any(), any()))
                .thenReturn(new EmbeddingResponse(new double[] {1, 2}, null));
        var builder = GeminiEmbeddingModel.builder().vertexAI(true).clientFactory(config -> client);
        assertMiss(builder, TEXT);
        assertMiss(builder.apiKey("first-key"), TEXT);
        try (var rotated = builder.apiKey("rotated-key").build()) {
            assertTrue(embed(rotated, TEXT).isCacheHit());
        }
        verify(client, times(2)).embedText(any(), any(), any());
    }

    @Test
    void isolatesMultimodalOptionsAndReusesInlineImage() {
        var client = mock(GeminiEmbeddingClient.class);
        when(client.embedMultimodalBytes(any(), any(), any(), any()))
                .thenReturn(new EmbeddingResponse(new double[] {1, 2}, null));
        var builder =
                GeminiEmbeddingModel.builder()
                        .apiKey("test-key")
                        .modelName("gemini-embedding-2")
                        .clientFactory(config -> client);
        var image =
                ImageBlock.builder()
                        .source(Base64Source.builder().mediaType("image/png").data("AQID").build())
                        .build();
        assertMiss(builder, image);
        assertMiss(builder.documentOcr(true), image);
        assertMiss(builder.audioTrackExtraction(false), image);
        try (var model = builder.build()) {
            assertTrue(embed(model, image).isCacheHit());
        }
        verify(client, times(3)).embedMultimodalBytes(any(), any(), any(), any());
    }

    private void assertMiss(GeminiEmbeddingModel.Builder builder, ContentBlock block) {
        try (var model = builder.build()) {
            assertFalse(embed(model, block).isCacheHit());
        }
    }
}
