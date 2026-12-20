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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.genai.Client;
import com.google.genai.types.ContentEmbedding;
import com.google.genai.types.ContentEmbeddingStatistics;
import com.google.genai.types.EmbedContentConfig;
import com.google.genai.types.EmbedContentResponse;
import com.google.genai.types.UsageMetadata;
import io.agentscope.core.embedding.EmbeddingException;
import io.agentscope.core.embedding.EmbeddingResponse;
import io.agentscope.core.embedding.EmbeddingUsage;
import io.agentscope.core.message.AudioBlock;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.FileIdSource;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.message.VideoBlock;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.rag.knowledge.SimpleKnowledge;
import io.agentscope.core.rag.model.Document;
import io.agentscope.core.rag.model.DocumentMetadata;
import io.agentscope.core.rag.model.RetrieveConfig;
import io.agentscope.core.rag.store.InMemoryStore;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.test.StepVerifier;

/**
 * Unit tests for {@link GeminiEmbeddingModel} and {@link GoogleGenAiEmbeddingClient}.
 */
@Tag("unit")
@DisplayName("GeminiEmbeddingModel Unit Tests")
class GeminiEmbeddingModelTest {

    private static final String TEST_API_KEY = "test-gemini-api-key";
    private static final String SAMPLE_BASE64 =
            Base64.getEncoder().encodeToString("sample-bytes".getBytes(StandardCharsets.UTF_8));

    @Test
    @DisplayName("Should build with defaults and expose model metadata")
    void testBuilderDefaults() {
        try (GeminiEmbeddingModel model =
                GeminiEmbeddingModel.builder().apiKey(TEST_API_KEY).build()) {
            assertEquals(GeminiEmbeddingModel.DEFAULT_MODEL_NAME, model.getModelName());
            assertEquals(-1, model.getDimensions());
            assertFalse(model.isMultimodal());
        }
    }

    @Test
    @DisplayName("Should support outputDimensionality alias and multimodal model detection")
    void testBuilderOptionsAndMultimodalDetection() {
        try (GeminiEmbeddingModel model =
                GeminiEmbeddingModel.builder()
                        .apiKey(TEST_API_KEY)
                        .modelName("gemini-embedding-2-exp")
                        .outputDimensionality(768)
                        .taskType("RETRIEVAL_DOCUMENT")
                        .title("Guide")
                        .autoTruncate(true)
                        .documentOcr(true)
                        .audioTrackExtraction(false)
                        .build()) {
            assertEquals("gemini-embedding-2-exp", model.getModelName());
            assertEquals(768, model.getDimensions());
            assertTrue(model.isMultimodal());
        }

        assertTrue(GeminiEmbeddingModel.isMultimodalModel("gemini-embedding-2"));
        assertTrue(GeminiEmbeddingModel.isMultimodalModel("models/gemini-embedding-2-preview"));
        assertFalse(GeminiEmbeddingModel.isMultimodalModel("gemini-embedding-001"));
        assertFalse(GeminiEmbeddingModel.isMultimodalModel("models/gemini-embedding-001"));
    }

    @Test
    @DisplayName("Should allow Vertex AI configuration without apiKey")
    void testVertexAiBuilderWithoutApiKey() {
        try (GeminiEmbeddingModel model =
                GeminiEmbeddingModel.builder()
                        .project("my-gcp-project")
                        .location("us-central1")
                        .modelName("gemini-embedding-001")
                        .dimensions(768)
                        .build()) {
            assertEquals("gemini-embedding-001", model.getModelName());
            assertEquals(768, model.getDimensions());
        }
    }

    @Test
    @DisplayName("Should validate required builder parameters")
    void testBuilderValidation() {
        assertThrows(IllegalStateException.class, () -> GeminiEmbeddingModel.builder().build());
        assertThrows(
                IllegalStateException.class,
                () -> GeminiEmbeddingModel.builder().apiKey("  ").build());
        assertThrows(
                IllegalStateException.class,
                () -> GeminiEmbeddingModel.builder().apiKey(TEST_API_KEY).modelName("").build());
        assertThrows(
                IllegalStateException.class,
                () -> GeminiEmbeddingModel.builder().apiKey(TEST_API_KEY).dimensions(0).build());
        assertThrows(
                IllegalStateException.class,
                () -> GeminiEmbeddingModel.builder().apiKey(TEST_API_KEY).dimensions(-5).build());
        assertThrows(
                IllegalStateException.class,
                () -> GeminiEmbeddingModel.builder().apiKey(TEST_API_KEY).taskType("  ").build());
        assertThrows(
                IllegalStateException.class,
                () -> GeminiEmbeddingModel.builder().project("  ").build());
        assertThrows(
                IllegalStateException.class,
                () -> GeminiEmbeddingModel.builder().location("").build());
    }

    @Test
    @DisplayName("Should embed text and forward taskType, title, and outputDimensionality")
    void testTextEmbedding() {
        GeminiEmbeddingClient mockClient = mock(GeminiEmbeddingClient.class);
        EmbeddingUsage usage =
                EmbeddingUsage.builder().inputTokens(5).totalTokens(5).time(0.02).build();
        when(mockClient.embedText(eq("gemini-embedding-001"), eq("hello world"), any()))
                .thenReturn(new EmbeddingResponse(new double[] {0.1, 0.2, 0.3}, usage));

        try (GeminiEmbeddingModel model =
                GeminiEmbeddingModel.builder()
                        .apiKey(TEST_API_KEY)
                        .modelName("gemini-embedding-001")
                        .dimensions(3)
                        .taskType("RETRIEVAL_QUERY")
                        .title("Query")
                        .autoTruncate(true)
                        .executionConfig(ExecutionConfig.builder().maxAttempts(1).build())
                        .clientFactory(cfg -> mockClient)
                        .build()) {

            StepVerifier.create(model.embed(TextBlock.builder().text("hello world").build()))
                    .assertNext(
                            response -> {
                                assertArrayEquals(
                                        new double[] {0.1, 0.2, 0.3},
                                        response.getEmbedding(),
                                        1e-6);
                                assertNotNull(response.getUsage());
                                assertEquals(5, response.getUsage().getInputTokens());
                                assertEquals(5, response.getUsage().getTotalTokens());
                            })
                    .verifyComplete();

            ArgumentCaptor<GeminiEmbeddingClient.RequestConfig> configCaptor =
                    ArgumentCaptor.forClass(GeminiEmbeddingClient.RequestConfig.class);
            verify(mockClient)
                    .embedText(
                            eq("gemini-embedding-001"), eq("hello world"), configCaptor.capture());
            assertEquals(3, configCaptor.getValue().outputDimensionality());
            assertEquals("RETRIEVAL_QUERY", configCaptor.getValue().taskType());
            assertEquals("Query", configCaptor.getValue().title());
            assertEquals(Boolean.TRUE, configCaptor.getValue().autoTruncate());
        }
    }

    @Test
    @DisplayName("Should reject null, empty, and non-text blocks on text-only model")
    void testTextModelRejectsInvalidInputs() {
        GeminiEmbeddingClient mockClient = mock(GeminiEmbeddingClient.class);
        try (GeminiEmbeddingModel model =
                GeminiEmbeddingModel.builder()
                        .apiKey(TEST_API_KEY)
                        .modelName("gemini-embedding-001")
                        .executionConfig(ExecutionConfig.builder().maxAttempts(1).build())
                        .clientFactory(cfg -> mockClient)
                        .build()) {

            StepVerifier.create(model.embed(null))
                    .expectErrorSatisfies(
                            err -> {
                                assertInstanceOf(EmbeddingException.class, err);
                                assertTrue(err.getMessage().contains("cannot be null"));
                            })
                    .verify();

            StepVerifier.create(model.embed(TextBlock.builder().text("   ").build()))
                    .expectErrorSatisfies(
                            err -> {
                                assertInstanceOf(EmbeddingException.class, err);
                                assertTrue(err.getMessage().contains("cannot be null or empty"));
                            })
                    .verify();

            ImageBlock imageBlock =
                    ImageBlock.builder()
                            .source(
                                    Base64Source.builder()
                                            .mediaType("image/png")
                                            .data(SAMPLE_BASE64)
                                            .build())
                            .build();
            StepVerifier.create(model.embed(imageBlock))
                    .expectErrorSatisfies(
                            err -> {
                                assertInstanceOf(EmbeddingException.class, err);
                                assertTrue(err.getMessage().contains("only supports TextBlock"));
                            })
                    .verify();

            DataBlock dataBlock =
                    DataBlock.builder()
                            .source(
                                    Base64Source.builder()
                                            .mediaType("image/png")
                                            .data(SAMPLE_BASE64)
                                            .build())
                            .build();
            StepVerifier.create(model.embed(dataBlock))
                    .expectError(EmbeddingException.class)
                    .verify();

            verifyNoInteractions(mockClient);
        }
    }

    @Test
    @DisplayName(
            "Should embed TextBlock, ImageBlock, AudioBlock, VideoBlock, and DataBlock on"
                    + " gemini-embedding-2")
    void testMultimodalEmbeddingSupportedBlocks() {
        GeminiEmbeddingClient mockClient = mock(GeminiEmbeddingClient.class);
        double[] vector = new double[] {0.5, 0.6};
        when(mockClient.embedMultimodalText(eq("gemini-embedding-2"), eq("multimodal text"), any()))
                .thenReturn(new EmbeddingResponse(vector, null));
        when(mockClient.embedMultimodalBytes(eq("gemini-embedding-2"), any(), any(), any()))
                .thenReturn(new EmbeddingResponse(vector, null));

        try (GeminiEmbeddingModel model =
                GeminiEmbeddingModel.builder()
                        .apiKey(TEST_API_KEY)
                        .modelName("gemini-embedding-2")
                        .dimensions(2)
                        .documentOcr(true)
                        .audioTrackExtraction(true)
                        .executionConfig(ExecutionConfig.builder().maxAttempts(1).build())
                        .clientFactory(cfg -> mockClient)
                        .build()) {

            // TextBlock
            StepVerifier.create(model.embed(TextBlock.builder().text("multimodal text").build()))
                    .assertNext(r -> assertArrayEquals(vector, r.getEmbedding(), 1e-6))
                    .verifyComplete();

            // ImageBlock (with MIME parameter normalized)
            ImageBlock imageBlock =
                    ImageBlock.builder()
                            .source(
                                    Base64Source.builder()
                                            .mediaType("IMAGE/PNG; charset=binary")
                                            .data(SAMPLE_BASE64)
                                            .build())
                            .build();
            StepVerifier.create(model.embed(imageBlock))
                    .assertNext(r -> assertArrayEquals(vector, r.getEmbedding(), 1e-6))
                    .verifyComplete();

            // DataBlock with image MIME
            DataBlock imageDataBlock =
                    DataBlock.builder()
                            .source(
                                    Base64Source.builder()
                                            .mediaType("image/webp")
                                            .data(SAMPLE_BASE64)
                                            .build())
                            .build();
            StepVerifier.create(model.embed(imageDataBlock))
                    .assertNext(r -> assertArrayEquals(vector, r.getEmbedding(), 1e-6))
                    .verifyComplete();

            // DataBlock with PDF MIME
            DataBlock pdfDataBlock =
                    DataBlock.builder()
                            .source(
                                    Base64Source.builder()
                                            .mediaType("application/pdf")
                                            .data(SAMPLE_BASE64)
                                            .build())
                            .build();
            StepVerifier.create(model.embed(pdfDataBlock))
                    .assertNext(r -> assertArrayEquals(vector, r.getEmbedding(), 1e-6))
                    .verifyComplete();

            // AudioBlock & VideoBlock
            AudioBlock audioBlock =
                    AudioBlock.builder()
                            .source(
                                    Base64Source.builder()
                                            .mediaType("audio/mp3")
                                            .data(SAMPLE_BASE64)
                                            .build())
                            .build();
            VideoBlock videoBlock =
                    VideoBlock.builder()
                            .source(
                                    Base64Source.builder()
                                            .mediaType("video/mp4")
                                            .data(SAMPLE_BASE64)
                                            .build())
                            .build();
            StepVerifier.create(model.embed(audioBlock))
                    .assertNext(r -> assertArrayEquals(vector, r.getEmbedding(), 1e-6))
                    .verifyComplete();
            StepVerifier.create(model.embed(videoBlock))
                    .assertNext(r -> assertArrayEquals(vector, r.getEmbedding(), 1e-6))
                    .verifyComplete();

            byte[] expectedBytes = "sample-bytes".getBytes(StandardCharsets.UTF_8);
            verify(mockClient)
                    .embedMultimodalBytes(
                            eq("gemini-embedding-2"), eq(expectedBytes), eq("image/png"), any());
            verify(mockClient)
                    .embedMultimodalBytes(
                            eq("gemini-embedding-2"), eq(expectedBytes), eq("image/webp"), any());
            verify(mockClient)
                    .embedMultimodalBytes(
                            eq("gemini-embedding-2"),
                            eq(expectedBytes),
                            eq("application/pdf"),
                            any());
            verify(mockClient)
                    .embedMultimodalBytes(
                            eq("gemini-embedding-2"), eq(expectedBytes), eq("audio/mp3"), any());
            verify(mockClient)
                    .embedMultimodalBytes(
                            eq("gemini-embedding-2"), eq(expectedBytes), eq("video/mp4"), any());
        }
    }

    @Test
    @DisplayName("Should reject unsupported sources, MIME types, and blocks on multimodal model")
    void testMultimodalRejectsUnsupportedInputs() {
        GeminiEmbeddingClient mockClient = mock(GeminiEmbeddingClient.class);
        try (GeminiEmbeddingModel model =
                GeminiEmbeddingModel.builder()
                        .apiKey(TEST_API_KEY)
                        .modelName("gemini-embedding-2")
                        .executionConfig(ExecutionConfig.builder().maxAttempts(1).build())
                        .clientFactory(cfg -> mockClient)
                        .build()) {

            // URLSource rejected (matches Python upstream)
            ImageBlock urlImage =
                    ImageBlock.builder()
                            .source(
                                    URLSource.builder()
                                            .url(
                                                    "https://example.com/a.png?signature=test-signature")
                                            .build())
                            .build();
            StepVerifier.create(model.embed(urlImage))
                    .expectErrorSatisfies(
                            err -> {
                                assertInstanceOf(EmbeddingException.class, err);
                                assertTrue(err.getMessage().contains("Base64Source"));
                                assertFalse(err.getMessage().contains("test-signature"));
                                assertFalse(err.getMessage().contains("example.com"));
                            })
                    .verify();

            // FileIdSource rejected
            DataBlock fileIdData =
                    DataBlock.builder()
                            .source(
                                    FileIdSource.builder()
                                            .provider("gemini")
                                            .fileId("files/123")
                                            .build())
                            .build();
            StepVerifier.create(model.embed(fileIdData))
                    .expectError(EmbeddingException.class)
                    .verify();

            // Non-image MIME inside ImageBlock rejected
            ImageBlock wrongMimeImage =
                    ImageBlock.builder()
                            .source(
                                    Base64Source.builder()
                                            .mediaType("application/pdf")
                                            .data(SAMPLE_BASE64)
                                            .build())
                            .build();
            StepVerifier.create(model.embed(wrongMimeImage))
                    .expectErrorSatisfies(
                            err -> {
                                assertInstanceOf(EmbeddingException.class, err);
                                assertTrue(err.getMessage().contains("image/*"));
                            })
                    .verify();

            // Unsupported MIME in DataBlock rejected
            DataBlock zipData =
                    DataBlock.builder()
                            .source(
                                    Base64Source.builder()
                                            .mediaType("application/zip")
                                            .data(SAMPLE_BASE64)
                                            .build())
                            .build();
            StepVerifier.create(model.embed(zipData))
                    .expectErrorSatisfies(
                            err -> {
                                assertInstanceOf(EmbeddingException.class, err);
                                assertTrue(err.getMessage().contains("Unsupported MIME type"));
                            })
                    .verify();

            // Invalid base64 rejected
            DataBlock badBase64 =
                    DataBlock.builder()
                            .source(
                                    Base64Source.builder()
                                            .mediaType("image/png")
                                            .data("%%%not-base64%%%")
                                            .build())
                            .build();
            StepVerifier.create(model.embed(badBase64))
                    .expectErrorSatisfies(
                            err -> {
                                assertInstanceOf(EmbeddingException.class, err);
                                assertTrue(err.getMessage().contains("Invalid Base64"));
                            })
                    .verify();

            // Unsupported ContentBlock type rejected
            StepVerifier.create(model.embed(ThinkingBlock.builder().thinking("hmm").build()))
                    .expectError(EmbeddingException.class)
                    .verify();

            verifyNoInteractions(mockClient);
        }
    }

    @Test
    @DisplayName(
            "Should parse response vectors and extract usage across all Gemini response shapes")
    void testParseResponseAndUsageExtraction() {
        Instant start = Instant.now();

        // 1. Both promptTokenCount and totalTokenCount present
        EmbedContentResponse fullUsageResponse =
                EmbedContentResponse.builder()
                        .embeddings(
                                List.of(
                                        ContentEmbedding.builder()
                                                .values(List.of(0.1f, 0.2f))
                                                .build()))
                        .usageMetadata(
                                UsageMetadata.builder()
                                        .promptTokenCount(12)
                                        .totalTokenCount(15)
                                        .build())
                        .build();
        EmbeddingResponse parsedFull =
                GoogleGenAiEmbeddingClient.parseResponse(
                        "gemini-embedding-001", fullUsageResponse, start);
        assertArrayEquals(new double[] {0.1, 0.2}, parsedFull.getEmbedding(), 1e-6);
        assertNotNull(parsedFull.getUsage());
        assertEquals(12, parsedFull.getUsage().getInputTokens());
        assertEquals(15, parsedFull.getUsage().getTotalTokens());

        // 2. Only promptTokenCount present -> mirrored to totalTokens
        EmbedContentResponse promptOnlyResponse =
                EmbedContentResponse.builder()
                        .embeddings(
                                List.of(ContentEmbedding.builder().values(List.of(1.0f)).build()))
                        .usageMetadata(UsageMetadata.builder().promptTokenCount(7).build())
                        .build();
        EmbeddingResponse parsedPromptOnly =
                GoogleGenAiEmbeddingClient.parseResponse(
                        "gemini-embedding-001", promptOnlyResponse, start);
        assertNotNull(parsedPromptOnly.getUsage());
        assertEquals(7, parsedPromptOnly.getUsage().getInputTokens());
        assertEquals(7, parsedPromptOnly.getUsage().getTotalTokens());

        // 3. Vertex AI statistics.tokenCount fallback
        EmbedContentResponse vertexStatsResponse =
                EmbedContentResponse.builder()
                        .embeddings(
                                List.of(
                                        ContentEmbedding.builder()
                                                .values(List.of(0.25f))
                                                .statistics(
                                                        ContentEmbeddingStatistics.builder()
                                                                .tokenCount(9.0f)
                                                                .build())
                                                .build()))
                        .build();
        EmbeddingResponse parsedVertex =
                GoogleGenAiEmbeddingClient.parseResponse(
                        "gemini-embedding-001", vertexStatsResponse, start);
        assertNotNull(parsedVertex.getUsage());
        assertEquals(9, parsedVertex.getUsage().getInputTokens());
        assertEquals(9, parsedVertex.getUsage().getTotalTokens());

        // 4. No usageMetadata or statistics -> null usage (consistent with #3589)
        EmbedContentResponse noUsageResponse =
                EmbedContentResponse.builder()
                        .embeddings(
                                List.of(ContentEmbedding.builder().values(List.of(0.5f)).build()))
                        .build();
        EmbeddingResponse parsedNoUsage =
                GoogleGenAiEmbeddingClient.parseResponse(
                        "gemini-embedding-001", noUsageResponse, start);
        assertNull(parsedNoUsage.getUsage());

        // 5. Empty / null responses throw EmbeddingException
        assertThrows(
                EmbeddingException.class,
                () ->
                        GoogleGenAiEmbeddingClient.parseResponse(
                                "gemini-embedding-001", null, start));
        assertThrows(
                EmbeddingException.class,
                () ->
                        GoogleGenAiEmbeddingClient.parseResponse(
                                "gemini-embedding-001",
                                EmbedContentResponse.builder().embeddings(List.of()).build(),
                                start));
        assertThrows(
                EmbeddingException.class,
                () ->
                        GoogleGenAiEmbeddingClient.parseResponse(
                                "gemini-embedding-001",
                                EmbedContentResponse.builder()
                                        .embeddings(
                                                List.of(
                                                        ContentEmbedding.builder()
                                                                .values(List.of())
                                                                .build()))
                                        .build(),
                                start));
    }

    @Test
    @DisplayName("Should apply v1beta default only for Developer API without explicit version")
    void testDefaultApiVersionBehavior() {
        Client devClient = mock(Client.class);
        when(devClient.vertexAI()).thenReturn(false);

        // Developer API, no explicit apiVersion, no env var -> v1beta
        GoogleGenAiEmbeddingClient devWrapper =
                new GoogleGenAiEmbeddingClient(devClient, key -> null);
        EmbedContentConfig devConfig =
                devWrapper.buildEmbedContentConfig(
                        new GeminiEmbeddingClient.RequestConfig(
                                256, "RETRIEVAL_DOCUMENT", null, null, null, null, null));
        assertEquals("v1beta", devConfig.httpOptions().flatMap(h -> h.apiVersion()).orElse(null));
        assertEquals(256, devConfig.outputDimensionality().orElse(null));
        assertEquals("RETRIEVAL_DOCUMENT", devConfig.taskType().orElse(null));

        // Developer API with GOOGLE_GENAI_API_VERSION set -> do not override
        GoogleGenAiEmbeddingClient envWrapper =
                new GoogleGenAiEmbeddingClient(devClient, key -> "v1");
        EmbedContentConfig envConfig =
                envWrapper.buildEmbedContentConfig(
                        new GeminiEmbeddingClient.RequestConfig(
                                null, null, null, null, null, null, null));
        assertTrue(envConfig.httpOptions().isEmpty());
        assertTrue(envConfig.outputDimensionality().isEmpty());

        // Vertex AI client -> do not force v1beta
        Client vertexClient = mock(Client.class);
        when(vertexClient.vertexAI()).thenReturn(true);
        GoogleGenAiEmbeddingClient vertexWrapper =
                new GoogleGenAiEmbeddingClient(vertexClient, key -> null);
        EmbedContentConfig vertexConfig =
                vertexWrapper.buildEmbedContentConfig(
                        new GeminiEmbeddingClient.RequestConfig(
                                null, null, null, null, null, null, null));
        assertTrue(vertexConfig.httpOptions().isEmpty());
    }

    @Test
    @DisplayName("Should apply ExecutionConfig timeout and retry")
    void testTimeoutAndRetry() {
        GeminiEmbeddingClient slowClient = mock(GeminiEmbeddingClient.class);
        when(slowClient.embedText(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            Thread.sleep(200);
                            return new EmbeddingResponse(new double[] {1.0}, null);
                        });

        try (GeminiEmbeddingModel timeoutModel =
                GeminiEmbeddingModel.builder()
                        .apiKey(TEST_API_KEY)
                        .executionConfig(
                                ExecutionConfig.builder()
                                        .timeout(Duration.ofMillis(30))
                                        .maxAttempts(1)
                                        .build())
                        .clientFactory(cfg -> slowClient)
                        .build()) {
            StepVerifier.create(timeoutModel.embed(TextBlock.builder().text("slow").build()))
                    .expectErrorSatisfies(
                            err -> {
                                assertInstanceOf(EmbeddingException.class, err);
                                assertTrue(err.getMessage().contains("timeout"));
                            })
                    .verify(Duration.ofSeconds(5));
        }

        GeminiEmbeddingClient flakyClient = mock(GeminiEmbeddingClient.class);
        when(flakyClient.embedText(any(), any(), any()))
                .thenThrow(new RuntimeException("transient network error"))
                .thenReturn(new EmbeddingResponse(new double[] {0.42}, null));

        try (GeminiEmbeddingModel retryModel =
                GeminiEmbeddingModel.builder()
                        .apiKey(TEST_API_KEY)
                        .executionConfig(
                                ExecutionConfig.builder()
                                        .maxAttempts(2)
                                        .initialBackoff(Duration.ofMillis(10))
                                        .maxBackoff(Duration.ofMillis(20))
                                        .build())
                        .clientFactory(cfg -> flakyClient)
                        .build()) {
            StepVerifier.create(retryModel.embed(TextBlock.builder().text("retry").build()))
                    .assertNext(r -> assertArrayEquals(new double[] {0.42}, r.getEmbedding(), 1e-6))
                    .verifyComplete();
        }
    }

    @Test
    @DisplayName("Should integrate directly with SimpleKnowledge and usageListener")
    void testSimpleKnowledgeIntegration() {
        GeminiEmbeddingClient mockClient = mock(GeminiEmbeddingClient.class);
        when(mockClient.embedText(eq("gemini-embedding-001"), eq("AgentScope Java RAG"), any()))
                .thenReturn(
                        new EmbeddingResponse(
                                new double[] {1.0, 0.0, 0.0},
                                EmbeddingUsage.builder()
                                        .inputTokens(4)
                                        .totalTokens(4)
                                        .time(0.01)
                                        .build()));
        when(mockClient.embedText(eq("gemini-embedding-001"), eq("RAG query"), any()))
                .thenReturn(new EmbeddingResponse(new double[] {0.95, 0.05, 0.0}, null));

        List<EmbeddingUsage> observedUsages = new ArrayList<>();
        try (GeminiEmbeddingModel model =
                GeminiEmbeddingModel.builder()
                        .apiKey(TEST_API_KEY)
                        .modelName("gemini-embedding-001")
                        .dimensions(3)
                        .executionConfig(ExecutionConfig.builder().maxAttempts(1).build())
                        .clientFactory(cfg -> mockClient)
                        .build()) {
            InMemoryStore store = InMemoryStore.builder().dimensions(3).build();
            SimpleKnowledge knowledge =
                    SimpleKnowledge.builder()
                            .embeddingModel(model)
                            .embeddingStore(store)
                            .usageListener(observedUsages::add)
                            .build();

            Document doc =
                    new Document(
                            new DocumentMetadata(
                                    TextBlock.builder().text("AgentScope Java RAG").build(),
                                    "doc-1",
                                    "0"));
            knowledge.addDocuments(List.of(doc)).block(Duration.ofSeconds(5));

            AtomicReference<List<Document>> retrieved = new AtomicReference<>();
            StepVerifier.create(
                            knowledge.retrieve(
                                    "RAG query",
                                    RetrieveConfig.builder().limit(1).scoreThreshold(0.5).build()))
                    .assertNext(
                            docs -> {
                                retrieved.set(docs);
                                assertEquals(1, docs.size());
                                assertEquals("doc-1", docs.get(0).getMetadata().getDocId());
                            })
                    .verifyComplete();

            // Only the document call reported usage; the null-usage query skipped the listener.
            assertEquals(1, observedUsages.size());
            assertEquals(4, observedUsages.get(0).getTotalTokens());
        }
    }
}
