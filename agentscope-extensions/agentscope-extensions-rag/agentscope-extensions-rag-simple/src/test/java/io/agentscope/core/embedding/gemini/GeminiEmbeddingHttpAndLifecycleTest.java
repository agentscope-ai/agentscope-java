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
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.genai.Client;
import io.agentscope.core.embedding.EmbeddingException;
import io.agentscope.core.embedding.EmbeddingResponse;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ExecutionConfig;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import reactor.core.Disposable;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;

/**
 * Local HTTP wire-format, non-blocking scheduler, and client-lifecycle tests for
 * {@link GeminiEmbedding}.
 */
@Tag("unit")
@DisplayName("GeminiEmbedding HTTP and Lifecycle Tests")
class GeminiEmbeddingHttpAndLifecycleTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TEST_API_KEY = "test-gemini-key";
    private static final TextBlock HELLO = TextBlock.builder().text("hello").build();

    @Test
    @DisplayName(
            "Should send text embedding request to v1beta with outputDimensionality and taskType")
    void testRealSdkTextEmbeddingHttpWireFormat() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(
                    new MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "application/json")
                            .setBody(
                                    "{\"embeddings\":[{\"values\":[0.1,0.2,0.3]}],"
                                            + "\"usageMetadata\":{\"promptTokenCount\":6,"
                                            + "\"totalTokenCount\":6}}"));
            server.start();

            try (GeminiEmbedding model =
                    GeminiEmbedding.builder()
                            .apiKey(TEST_API_KEY)
                            .baseUrl(server.url("/").toString())
                            .modelName("gemini-embedding-001")
                            .dimensions(3)
                            .taskType("RETRIEVAL_DOCUMENT")
                            .title("Doc Title")
                            .executionConfig(ExecutionConfig.builder().maxAttempts(1).build())
                            .build()) {

                EmbeddingResponse response = model.embed(HELLO).block(Duration.ofSeconds(10));
                assertNotNull(response);
                assertArrayEquals(new double[] {0.1, 0.2, 0.3}, response.getEmbedding(), 1e-6);
                assertNotNull(response.getUsage());
                assertEquals(6, response.getUsage().getInputTokens());
                assertEquals(6, response.getUsage().getTotalTokens());
            }

            RecordedRequest request = server.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(request);
            assertTrue(
                    request.getPath().startsWith("/v1beta/models/gemini-embedding-001"),
                    "Expected v1beta developer API path, got: " + request.getPath());

            JsonNode body = JSON.readTree(request.getBody().readUtf8());
            JsonNode firstRequest = body.has("requests") ? body.get("requests").get(0) : body;
            assertEquals(3, firstRequest.get("outputDimensionality").asInt());
            assertEquals("RETRIEVAL_DOCUMENT", firstRequest.get("taskType").asText());
            assertEquals("Doc Title", firstRequest.get("title").asText());
        }
    }

    @Test
    @DisplayName("Should omit outputDimensionality and respect explicit apiVersion when configured")
    void testOptionalDimensionsAndExplicitApiVersion() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(
                    new MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "application/json")
                            .setBody("{\"embeddings\":[{\"values\":[0.25,0.75]}]}"));
            server.start();

            try (GeminiEmbedding model =
                    GeminiEmbedding.builder()
                            .apiKey(TEST_API_KEY)
                            .baseUrl(server.url("/").toString())
                            .apiVersion("v1")
                            .modelName("gemini-embedding-001")
                            .executionConfig(ExecutionConfig.builder().maxAttempts(1).build())
                            .build()) {

                assertEquals(-1, model.getDimensions());
                EmbeddingResponse response = model.embed(HELLO).block(Duration.ofSeconds(10));
                assertNotNull(response);
                assertArrayEquals(new double[] {0.25, 0.75}, response.getEmbedding(), 1e-6);
                assertNull(response.getUsage());
            }

            RecordedRequest request = server.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(request);
            assertTrue(
                    request.getPath().startsWith("/v1/models/gemini-embedding-001"),
                    "Expected explicit v1 path, got: " + request.getPath());

            JsonNode body = JSON.readTree(request.getBody().readUtf8());
            JsonNode firstRequest = body.has("requests") ? body.get("requests").get(0) : body;
            assertFalse(
                    firstRequest.has("outputDimensionality"),
                    "outputDimensionality must be omitted when dimensions is unset");
        }
    }

    @Test
    @DisplayName("Should serialize inline multimodal image and DataBlock bytes over HTTP")
    void testRealSdkMultimodalHttpWireFormat() throws Exception {
        byte[] pngBytes = "fake-png-bytes".getBytes(StandardCharsets.UTF_8);
        String base64 = Base64.getEncoder().encodeToString(pngBytes);

        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(
                    new MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "application/json")
                            .setBody("{\"embeddings\":[{\"values\":[0.9,0.1]}]}"));
            server.enqueue(
                    new MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "application/json")
                            .setBody("{\"embeddings\":[{\"values\":[0.8,0.2]}]}"));
            server.start();

            try (GeminiEmbedding model =
                    GeminiEmbedding.builder()
                            .apiKey(TEST_API_KEY)
                            .baseUrl(server.url("/").toString())
                            .modelName("gemini-embedding-2")
                            .dimensions(2)
                            .executionConfig(ExecutionConfig.builder().maxAttempts(1).build())
                            .build()) {

                ImageBlock imageBlock =
                        ImageBlock.builder()
                                .source(
                                        Base64Source.builder()
                                                .mediaType("image/png")
                                                .data(base64)
                                                .build())
                                .build();
                EmbeddingResponse imageResp = model.embed(imageBlock).block(Duration.ofSeconds(10));
                assertNotNull(imageResp);
                assertArrayEquals(new double[] {0.9, 0.1}, imageResp.getEmbedding(), 1e-6);

                DataBlock dataBlock =
                        DataBlock.builder()
                                .source(
                                        Base64Source.builder()
                                                .mediaType("image/jpeg")
                                                .data(base64)
                                                .build())
                                .build();
                EmbeddingResponse dataResp = model.embed(dataBlock).block(Duration.ofSeconds(10));
                assertNotNull(dataResp);
                assertArrayEquals(new double[] {0.8, 0.2}, dataResp.getEmbedding(), 1e-6);
            }

            RecordedRequest req1 = server.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(req1);
            assertTrue(req1.getPath().startsWith("/v1beta/models/gemini-embedding-2"));
            String req1Body = req1.getBody().readUtf8();
            assertTrue(req1Body.contains("\"mimeType\":\"image/png\""), req1Body);
            assertTrue(req1Body.contains(base64), req1Body);

            RecordedRequest req2 = server.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(req2);
            String req2Body = req2.getBody().readUtf8();
            assertTrue(req2Body.contains("\"mimeType\":\"image/jpeg\""), req2Body);
            assertTrue(req2Body.contains(base64), req2Body);
        }
    }

    @Test
    @DisplayName(
            "Should run synchronous Google GenAI SDK calls off non-blocking subscriber threads")
    void synchronousSdkCallRunsOffNonBlockingSubscriberThread() throws Exception {
        MockWebServer server = new MockWebServer();
        CountDownLatch requestReceived = new CountDownLatch(1);
        CountDownLatch releaseResponse = new CountDownLatch(1);
        server.setDispatcher(
                new Dispatcher() {
                    @Override
                    public MockResponse dispatch(RecordedRequest request)
                            throws InterruptedException {
                        requestReceived.countDown();
                        releaseResponse.await();
                        return new MockResponse()
                                .setResponseCode(200)
                                .setHeader("Content-Type", "application/json")
                                .setBody("{\"embeddings\":[{\"values\":[0.5]}]}");
                    }
                });
        server.start();

        Scheduler subscriberScheduler = Schedulers.newSingle("gemini-embedding-subscriber");
        CountDownLatch markerRan = new CountDownLatch(1);
        CountDownLatch completed = new CountDownLatch(1);
        AtomicReference<EmbeddingResponse> response = new AtomicReference<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        Disposable subscription = null;
        boolean requestObserved;
        boolean markerObserved;
        try (GeminiEmbedding model =
                GeminiEmbedding.builder()
                        .apiKey(TEST_API_KEY)
                        .baseUrl(server.url("/").toString())
                        .modelName("gemini-embedding-001")
                        .dimensions(1)
                        .executionConfig(ExecutionConfig.builder().maxAttempts(1).build())
                        .build()) {
            subscription =
                    model.embed(HELLO)
                            .subscribeOn(subscriberScheduler)
                            .subscribe(
                                    response::set,
                                    throwable -> {
                                        error.set(throwable);
                                        completed.countDown();
                                    },
                                    completed::countDown);

            requestObserved = requestReceived.await(15, TimeUnit.SECONDS);
            subscriberScheduler.schedule(markerRan::countDown);
            markerObserved = markerRan.await(5, TimeUnit.SECONDS);
        } finally {
            releaseResponse.countDown();
            completed.await(5, TimeUnit.SECONDS);
            if (subscription != null) {
                subscription.dispose();
            }
            subscriberScheduler.dispose();
            server.shutdown();
        }

        assertTrue(requestObserved, "Local server should receive the Gemini SDK request");
        assertTrue(
                markerObserved,
                "Synchronous Gemini SDK call must not block the subscriber scheduler");
        assertNull(error.get());
        assertNotNull(response.get());
        assertEquals(0.5, response.get().getEmbedding()[0], 1e-6);
    }

    @Test
    @DisplayName("A concurrent subscription should return while the SDK client is initializing")
    void subscriptionDoesNotWaitForClientInitialization() throws Exception {
        CountDownLatch initializing = new CountDownLatch(1);
        CompletableFuture<Void> release = new CompletableFuture<>();
        GeminiEmbeddingClient client = mock(GeminiEmbeddingClient.class);
        when(client.embedText(any(), any(), any()))
                .thenReturn(new EmbeddingResponse(new double[] {0.1, 0.2}, null));

        try (GeminiEmbedding model =
                GeminiEmbedding.builder()
                        .apiKey(TEST_API_KEY)
                        .clientFactory(
                                cfg -> {
                                    initializing.countDown();
                                    release.join();
                                    return client;
                                })
                        .build()) {
            var first = model.embed(HELLO).toFuture();
            var loop = Schedulers.newSingle("gemini-subscriber");
            CompletableFuture<EmbeddingResponse> second;
            try {
                assertTrue(initializing.await(5, TimeUnit.SECONDS));
                second =
                        CompletableFuture.supplyAsync(
                                        () -> model.embed(HELLO).toFuture(), loop::schedule)
                                .get(5, TimeUnit.SECONDS);
                assertFalse(second.isDone());
            } finally {
                release.complete(null);
                loop.dispose();
            }
            assertNotNull(first.get(5, TimeUnit.SECONDS));
            assertNotNull(second.get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    @DisplayName("The SDK should close a stalled connection even after the reactive timeout")
    void stalledConnectionClosesAfterTimeout() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
                GeminiEmbedding model =
                        GeminiEmbedding.builder()
                                .apiKey(TEST_API_KEY)
                                .vertexAI(false)
                                .baseUrl("http://127.0.0.1:" + server.getLocalPort() + "/")
                                .executionConfig(
                                        ExecutionConfig.builder()
                                                .timeout(Duration.ofSeconds(3))
                                                .maxAttempts(1)
                                                .build())
                                .build()) {
            server.setSoTimeout(5000);
            var result = model.embed(HELLO).toFuture();
            try (var socket = server.accept()) {
                socket.setSoTimeout(8000);
                // Read the request but never respond. EOF proves the client closed the socket.
                assertTrue(socket.getInputStream().transferTo(OutputStream.nullOutputStream()) > 0);
                ExecutionException failure =
                        assertThrows(
                                ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS));
                assertInstanceOf(EmbeddingException.class, failure.getCause());
            }
        }
    }

    @Test
    @DisplayName("Should lazily initialize and reuse a single SDK client across concurrent calls")
    void initializesOnlyOneClientDuringConcurrentFirstUse() throws Exception {
        AtomicInteger factoryCalls = new AtomicInteger();
        GeminiEmbeddingClient mockClient = mock(GeminiEmbeddingClient.class);
        when(mockClient.embedText(any(), any(), any()))
                .thenReturn(new EmbeddingResponse(new double[] {0.1, 0.2}, null));

        try (GeminiEmbedding model =
                GeminiEmbedding.builder()
                        .apiKey(TEST_API_KEY)
                        .modelName("gemini-embedding-001")
                        .dimensions(2)
                        .executionConfig(ExecutionConfig.builder().maxAttempts(1).build())
                        .clientFactory(
                                cfg -> {
                                    factoryCalls.incrementAndGet();
                                    return mockClient;
                                })
                        .build()) {

            // Creating a Mono without subscribing must not create a client.
            var pending = model.embed(HELLO);
            assertEquals(0, factoryCalls.get());

            int workers = 8;
            ExecutorService executor = Executors.newFixedThreadPool(workers);
            CountDownLatch ready = new CountDownLatch(workers);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> results = new ArrayList<>();
            try {
                for (int i = 0; i < workers; i++) {
                    final boolean subscribePending = (i == 0);
                    results.add(
                            executor.submit(
                                    () -> {
                                        ready.countDown();
                                        assertTrue(start.await(10, TimeUnit.SECONDS));
                                        if (subscribePending) {
                                            assertNotNull(pending.block(Duration.ofSeconds(5)));
                                        }
                                        for (int j = 0; j < 10; j++) {
                                            assertNotNull(
                                                    model.embed(HELLO)
                                                            .block(Duration.ofSeconds(5)));
                                        }
                                        return null;
                                    }));
                }
                assertTrue(ready.await(10, TimeUnit.SECONDS));
                start.countDown();
                for (Future<?> result : results) {
                    result.get(15, TimeUnit.SECONDS);
                }
            } finally {
                start.countDown();
                executor.shutdownNow();
                assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
            }

            assertEquals(1, factoryCalls.get(), "Exactly one SDK client must be initialized");
            verify(mockClient, times(81)).embedText(any(), any(), any());
        }

        verify(mockClient, times(1)).close();
    }

    @Test
    @DisplayName("Should reuse the initialized client across retries")
    void retryReusesInitializedClient() {
        AtomicInteger factoryCalls = new AtomicInteger();
        GeminiEmbeddingClient mockClient = mock(GeminiEmbeddingClient.class);
        when(mockClient.embedText(any(), any(), any()))
                .thenThrow(new IllegalStateException("temporary failure"))
                .thenReturn(new EmbeddingResponse(new double[] {0.1}, null));

        try (GeminiEmbedding model =
                GeminiEmbedding.builder()
                        .apiKey(TEST_API_KEY)
                        .executionConfig(
                                ExecutionConfig.builder()
                                        .maxAttempts(2)
                                        .initialBackoff(Duration.ofMillis(10))
                                        .maxBackoff(Duration.ofMillis(10))
                                        .build())
                        .clientFactory(
                                cfg -> {
                                    factoryCalls.incrementAndGet();
                                    return mockClient;
                                })
                        .build()) {
            assertNotNull(model.embed(HELLO).block(Duration.ofSeconds(5)));
            assertEquals(1, factoryCalls.get());
            verify(mockClient, times(2)).embedText(any(), any(), any());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("Should close client at most once and fail closed without entering retry pipeline")
    void closedModelDoesNotRetryEvenWhenRetriesAreEnabled(boolean initialized) {
        AtomicInteger factoryCalls = new AtomicInteger();
        AtomicInteger retryDecisions = new AtomicInteger();
        GeminiEmbeddingClient mockClient = mock(GeminiEmbeddingClient.class);
        when(mockClient.embedText(any(), any(), any()))
                .thenReturn(new EmbeddingResponse(new double[] {0.1}, null));

        GeminiEmbedding model =
                GeminiEmbedding.builder()
                        .apiKey(TEST_API_KEY)
                        .executionConfig(
                                ExecutionConfig.builder()
                                        .maxAttempts(2)
                                        .initialBackoff(Duration.ofMillis(10))
                                        .maxBackoff(Duration.ofMillis(10))
                                        .retryOn(
                                                err -> {
                                                    retryDecisions.incrementAndGet();
                                                    return true;
                                                })
                                        .build())
                        .clientFactory(
                                cfg -> {
                                    factoryCalls.incrementAndGet();
                                    return mockClient;
                                })
                        .build();

        if (initialized) {
            assertNotNull(model.embed(HELLO).block(Duration.ofSeconds(5)));
        }
        var pending = model.embed(HELLO);
        model.close();
        model.close();

        StepVerifier.withVirtualTime(() -> pending)
                .thenAwait(Duration.ofSeconds(1))
                .expectErrorSatisfies(
                        err ->
                                assertTrue(
                                        assertInstanceOf(EmbeddingException.class, err)
                                                .getMessage()
                                                .contains("closed")))
                .verify(Duration.ofSeconds(5));
        StepVerifier.withVirtualTime(() -> model.embed(HELLO))
                .thenAwait(Duration.ofSeconds(1))
                .expectErrorSatisfies(
                        err ->
                                assertTrue(
                                        assertInstanceOf(EmbeddingException.class, err)
                                                .getMessage()
                                                .contains("closed")))
                .verify(Duration.ofSeconds(5));

        assertEquals(0, retryDecisions.get(), "Closed models must bypass retry pipeline");
        if (initialized) {
            assertEquals(1, factoryCalls.get());
            verify(mockClient, times(1)).embedText(any(), any(), any());
            verify(mockClient, times(1)).close();
        } else {
            assertEquals(0, factoryCalls.get());
            verify(mockClient, times(0)).close();
        }
    }

    @Test
    @DisplayName("Should wrap HTTP server errors in EmbeddingException without hidden SDK retries")
    void testHttpErrorWrappedInEmbeddingException() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(
                    new MockResponse()
                            .setResponseCode(500)
                            .setHeader("Content-Type", "application/json")
                            .setBody("{\"error\":{\"code\":500,\"message\":\"internal error\"}}"));
            server.start();

            try (GeminiEmbedding model =
                    GeminiEmbedding.builder()
                            .apiKey(TEST_API_KEY)
                            .baseUrl(server.url("/").toString())
                            .executionConfig(ExecutionConfig.builder().maxAttempts(1).build())
                            .build()) {
                EmbeddingException error =
                        assertThrows(
                                EmbeddingException.class,
                                () -> model.embed(HELLO).block(Duration.ofSeconds(10)));
                assertEquals("gemini", error.getProvider());
                assertEquals("gemini-embedding-001", error.getModelName());
            }

            assertEquals(
                    1,
                    server.getRequestCount(),
                    "maxAttempts(1) must not trigger hidden SDK retries");
        }
    }

    @Test
    @DisplayName("Should retry HTTP 500 via ExecutionConfig and succeed on subsequent attempt")
    void testHttpErrorRetriedByExecutionConfig() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(
                    new MockResponse()
                            .setResponseCode(500)
                            .setHeader("Content-Type", "application/json")
                            .setBody("{\"error\":{\"code\":500,\"message\":\"transient\"}}"));
            server.enqueue(
                    new MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "application/json")
                            .setBody("{\"embeddings\":[{\"values\":[0.7,0.3]}]}"));
            server.start();

            try (GeminiEmbedding model =
                    GeminiEmbedding.builder()
                            .apiKey(TEST_API_KEY)
                            .baseUrl(server.url("/").toString())
                            .dimensions(2)
                            .executionConfig(
                                    ExecutionConfig.builder()
                                            .maxAttempts(2)
                                            .initialBackoff(Duration.ofMillis(10))
                                            .maxBackoff(Duration.ofMillis(20))
                                            .build())
                            .build()) {
                EmbeddingResponse response = model.embed(HELLO).block(Duration.ofSeconds(10));
                assertNotNull(response);
                assertArrayEquals(new double[] {0.7, 0.3}, response.getEmbedding(), 1e-6);
            }

            assertEquals(2, server.getRequestCount());
        }
    }

    @Test
    @DisplayName("Should propagate inferred Vertex AI mode during lazy SDK client initialization")
    void propagatesInferredVertexAiModeDuringLazyClientInitialization() {
        AtomicReference<GeminiEmbeddingClient.ClientConfig> captured = new AtomicReference<>();
        GeminiEmbeddingClient mockClient = mock(GeminiEmbeddingClient.class);
        when(mockClient.embedText(any(), any(), any()))
                .thenReturn(new EmbeddingResponse(new double[] {0.1, 0.2}, null));

        try (GeminiEmbedding model =
                GeminiEmbedding.builder()
                        .project("my-gcp-project")
                        .location("us-central1")
                        .dimensions(2)
                        .executionConfig(ExecutionConfig.builder().maxAttempts(1).build())
                        .clientFactory(
                                cfg -> {
                                    captured.set(cfg);
                                    return mockClient;
                                })
                        .build()) {
            // Client must remain uninitialized until first subscription.
            assertNull(captured.get());

            EmbeddingResponse response = model.embed(HELLO).block(Duration.ofSeconds(5));
            assertNotNull(response);
        }

        GeminiEmbeddingClient.ClientConfig vertexConfig = captured.get();
        assertNotNull(vertexConfig);
        assertEquals(Boolean.TRUE, vertexConfig.vertexAI());
        assertEquals("my-gcp-project", vertexConfig.project());
        assertEquals("us-central1", vertexConfig.location());

        Client.Builder clientBuilder = mock(Client.Builder.class);
        Client sdkClient = mock(Client.class);
        when(clientBuilder.build()).thenReturn(sdkClient);
        try (MockedStatic<Client> mockedClient = Mockito.mockStatic(Client.class)) {
            mockedClient.when(Client::builder).thenReturn(clientBuilder);

            assertEquals(sdkClient, GoogleGenAiEmbeddingClient.buildSdkClient(vertexConfig));
            verify(clientBuilder).vertexAI(true);
            verify(clientBuilder).project("my-gcp-project");
            verify(clientBuilder).location("us-central1");
            verify(clientBuilder).build();
        }

        // Standard Developer API without vertexAI(...) leaves vertexAI unset for SDK env detection.
        AtomicReference<GeminiEmbeddingClient.ClientConfig> capturedDev = new AtomicReference<>();
        try (GeminiEmbedding devModel =
                GeminiEmbedding.builder()
                        .apiKey(TEST_API_KEY)
                        .executionConfig(ExecutionConfig.builder().maxAttempts(1).build())
                        .clientFactory(
                                cfg -> {
                                    capturedDev.set(cfg);
                                    return mockClient;
                                })
                        .build()) {
            assertNotNull(devModel.embed(HELLO).block(Duration.ofSeconds(5)));
        }

        GeminiEmbeddingClient.ClientConfig devConfig = capturedDev.get();
        assertNotNull(devConfig);
        assertNull(devConfig.vertexAI());

        Client.Builder devClientBuilder = mock(Client.Builder.class);
        when(devClientBuilder.build()).thenReturn(sdkClient);
        try (MockedStatic<Client> mockedClient = Mockito.mockStatic(Client.class)) {
            mockedClient.when(Client::builder).thenReturn(devClientBuilder);

            assertEquals(sdkClient, GoogleGenAiEmbeddingClient.buildSdkClient(devConfig));
            verify(devClientBuilder).apiKey(TEST_API_KEY);
            verify(devClientBuilder, never()).vertexAI(anyBoolean());
            verify(devClientBuilder).build();
        }
    }
}
