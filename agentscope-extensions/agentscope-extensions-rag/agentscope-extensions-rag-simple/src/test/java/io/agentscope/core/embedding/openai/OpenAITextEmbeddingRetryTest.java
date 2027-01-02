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
package io.agentscope.core.embedding.openai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openai.core.http.Headers;
import com.openai.errors.OpenAIIoException;
import com.openai.errors.OpenAIRetryableException;
import com.openai.errors.OpenAIServiceException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.embedding.EmbeddingException;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ExecutionConfig;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import reactor.core.Exceptions;
import reactor.test.StepVerifier;

@Tag("unit")
class OpenAITextEmbeddingRetryTest {

    private static final String EMBEDDING_OK_BODY =
            """
            {
              "object": "list",
              "model": "text-embedding-3-small",
              "data": [
                {
                  "object": "embedding",
                  "index": 0,
                  "embedding": [0.1, 0.2, 0.3]
                }
              ],
              "usage": {
                "prompt_tokens": 2,
                "total_tokens": 2
              }
            }
            """;

    private static final String ERROR_BODY =
            """
            {
              "error": {
                "message": "transient error",
                "type": "api_error"
              }
            }
            """;

    private final TextBlock text = TextBlock.builder().text("hello").build();
    private HttpServer server;
    private OpenAITextEmbedding model;

    @AfterEach
    void tearDown() {
        if (model != null) {
            model.close();
        }
        if (server != null) {
            server.stop(0);
        }
    }

    private String startServer(
            AtomicInteger requestCount, IntFunction<MockResponse> responseSupplier)
            throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/v1/embeddings",
                exchange -> {
                    int attempt = requestCount.incrementAndGet();
                    MockResponse mockResponse = responseSupplier.apply(attempt);
                    writeResponse(exchange, mockResponse);
                });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    private void writeResponse(HttpExchange exchange, MockResponse mockResponse)
            throws IOException {
        byte[] bytes = mockResponse.body().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        if (mockResponse.shouldRetryHeader() != null) {
            exchange.getResponseHeaders().set("x-should-retry", mockResponse.shouldRetryHeader());
        }
        exchange.sendResponseHeaders(mockResponse.statusCode(), bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private OpenAITextEmbedding createModel(String baseUrl, ExecutionConfig executionConfig) {
        return OpenAITextEmbedding.builder()
                .apiKey("test-key")
                .baseUrl(baseUrl)
                .modelName("text-embedding-3-small")
                .dimensions(3)
                .executionConfig(executionConfig)
                .build();
    }

    private ExecutionConfig fastRetryConfig(int maxAttempts) {
        return ExecutionConfig.builder()
                .maxAttempts(maxAttempts)
                .initialBackoff(Duration.ofMillis(10))
                .maxBackoff(Duration.ofMillis(20))
                .build();
    }

    @Test
    void maxAttemptsOneDoesNotTriggerSdkRetriesOn429() throws IOException {
        AtomicInteger requests = new AtomicInteger();
        String baseUrl = startServer(requests, n -> new MockResponse(429, ERROR_BODY, null));
        model = createModel(baseUrl, fastRetryConfig(1));

        StepVerifier.create(model.embed(text)).expectError(EmbeddingException.class).verify();
        assertEquals(1, requests.get());
    }

    @Test
    void maxAttemptsOneDoesNotTriggerSdkRetriesOn503() throws IOException {
        AtomicInteger requests = new AtomicInteger();
        String baseUrl = startServer(requests, n -> new MockResponse(503, ERROR_BODY, null));
        model = createModel(baseUrl, fastRetryConfig(1));

        StepVerifier.create(model.embed(text)).expectError(EmbeddingException.class).verify();
        assertEquals(1, requests.get());
    }

    @Test
    void maxAttemptsThreeSendsExactlyThreeRequestsOn429() throws IOException {
        AtomicInteger requests = new AtomicInteger();
        String baseUrl = startServer(requests, n -> new MockResponse(429, ERROR_BODY, null));
        model = createModel(baseUrl, fastRetryConfig(3));

        StepVerifier.create(model.embed(text))
                .expectErrorMatches(
                        error ->
                                Exceptions.isRetryExhausted(error)
                                        && error.getCause() instanceof EmbeddingException)
                .verify();
        assertEquals(3, requests.get());
    }

    @Test
    void maxAttemptsThreeSendsExactlyThreeRequestsOn503() throws IOException {
        AtomicInteger requests = new AtomicInteger();
        String baseUrl = startServer(requests, n -> new MockResponse(503, ERROR_BODY, null));
        model = createModel(baseUrl, fastRetryConfig(3));

        StepVerifier.create(model.embed(text))
                .expectErrorMatches(
                        error ->
                                Exceptions.isRetryExhausted(error)
                                        && error.getCause() instanceof EmbeddingException)
                .verify();
        assertEquals(3, requests.get());
    }

    @Test
    void retriesOn429AndSucceedsWithinBudget() throws IOException {
        AtomicInteger requests = new AtomicInteger();
        String baseUrl =
                startServer(
                        requests,
                        n ->
                                n < 3
                                        ? new MockResponse(429, ERROR_BODY, null)
                                        : new MockResponse(200, EMBEDDING_OK_BODY, null));
        model = createModel(baseUrl, fastRetryConfig(3));

        StepVerifier.create(model.embed(text))
                .assertNext(response -> assertEquals(3, response.getEmbedding().length))
                .verifyComplete();
        assertEquals(3, requests.get());
    }

    @Test
    void xShouldRetryFalseStopsRetryOn429() throws IOException {
        AtomicInteger requests = new AtomicInteger();
        String baseUrl = startServer(requests, n -> new MockResponse(429, ERROR_BODY, "false"));
        model = createModel(baseUrl, fastRetryConfig(3));

        StepVerifier.create(model.embed(text)).expectError(EmbeddingException.class).verify();
        assertEquals(1, requests.get());
    }

    @Test
    void badRequestIsNotRetriedByDefault() throws IOException {
        AtomicInteger requests = new AtomicInteger();
        String baseUrl = startServer(requests, n -> new MockResponse(400, ERROR_BODY, null));
        model = createModel(baseUrl, fastRetryConfig(3));

        StepVerifier.create(model.embed(text)).expectError(EmbeddingException.class).verify();
        assertEquals(1, requests.get());
    }

    @Test
    void xShouldRetryTrueRetriesBadRequestWithinBudget() throws IOException {
        AtomicInteger requests = new AtomicInteger();
        String baseUrl = startServer(requests, n -> new MockResponse(400, ERROR_BODY, "true"));
        model = createModel(baseUrl, fastRetryConfig(2));

        StepVerifier.create(model.embed(text))
                .expectErrorMatches(
                        error ->
                                Exceptions.isRetryExhausted(error)
                                        && error.getCause() instanceof EmbeddingException)
                .verify();
        assertEquals(2, requests.get());
    }

    @Test
    void defaultBuilderConfigRetriesOn429AndSucceeds() throws IOException {
        AtomicInteger requests = new AtomicInteger();
        String baseUrl =
                startServer(
                        requests,
                        n ->
                                n == 1
                                        ? new MockResponse(429, ERROR_BODY, null)
                                        : new MockResponse(200, EMBEDDING_OK_BODY, null));
        model =
                OpenAITextEmbedding.builder()
                        .apiKey("test-key")
                        .baseUrl(baseUrl)
                        .modelName("text-embedding-3-small")
                        .dimensions(3)
                        .build();

        StepVerifier.create(model.embed(text))
                .assertNext(response -> assertEquals(3, response.getEmbedding().length))
                .verifyComplete();
        assertEquals(2, requests.get());
    }

    @Test
    void customRetryOnPredicateIsPreserved() throws IOException {
        AtomicInteger requests = new AtomicInteger();
        String baseUrl = startServer(requests, n -> new MockResponse(400, ERROR_BODY, null));
        ExecutionConfig customConfig =
                ExecutionConfig.builder()
                        .maxAttempts(2)
                        .initialBackoff(Duration.ofMillis(10))
                        .maxBackoff(Duration.ofMillis(20))
                        .retryOn(error -> true)
                        .build();
        model = createModel(baseUrl, customConfig);

        StepVerifier.create(model.embed(text))
                .expectErrorMatches(
                        error ->
                                Exceptions.isRetryExhausted(error)
                                        && error.getCause() instanceof EmbeddingException)
                .verify();
        assertEquals(2, requests.get());
    }

    @Test
    void isRetryableClassifiesOpenAiAndTransportErrors() {
        assertTrue(OpenAITextEmbedding.isRetryable(serviceError(408, null)));
        assertTrue(OpenAITextEmbedding.isRetryable(serviceError(409, null)));
        assertTrue(OpenAITextEmbedding.isRetryable(serviceError(429, null)));
        assertTrue(OpenAITextEmbedding.isRetryable(serviceError(500, null)));
        assertTrue(OpenAITextEmbedding.isRetryable(serviceError(400, "true")));
        assertFalse(OpenAITextEmbedding.isRetryable(serviceError(429, "false")));
        assertFalse(OpenAITextEmbedding.isRetryable(serviceError(400, null)));

        assertTrue(OpenAITextEmbedding.isRetryable(new OpenAIIoException("io error")));
        assertTrue(OpenAITextEmbedding.isRetryable(new OpenAIRetryableException("retryable")));
        assertTrue(
                OpenAITextEmbedding.isRetryable(
                        new EmbeddingException("wrap", new IOException(), "m", "openai")));
        assertTrue(
                OpenAITextEmbedding.isRetryable(
                        new EmbeddingException("wrap", new TimeoutException(), "m", "openai")));
        assertFalse(OpenAITextEmbedding.isRetryable(new RuntimeException("non-retryable")));
    }

    private static OpenAIServiceException serviceError(int statusCode, String shouldRetryHeader) {
        Headers.Builder headers = Headers.builder();
        if (shouldRetryHeader != null) {
            headers.put("x-should-retry", shouldRetryHeader);
        }
        OpenAIServiceException error = mock(OpenAIServiceException.class);
        if (shouldRetryHeader == null) {
            when(error.statusCode()).thenReturn(statusCode);
        }
        when(error.headers()).thenReturn(Optional.of(headers.build()));
        return error;
    }

    private record MockResponse(int statusCode, String body, String shouldRetryHeader) {}
}
