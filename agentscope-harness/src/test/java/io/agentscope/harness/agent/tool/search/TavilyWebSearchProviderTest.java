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
package io.agentscope.harness.agent.tool.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.message.ToolErrorKind;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class TavilyWebSearchProviderTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HttpServer server;
    private AtomicReference<String> requestBody;
    private AtomicReference<String> authorization;
    private AtomicInteger requestCount;
    private AtomicInteger responseStatus;
    private AtomicReference<String> responseBody;
    private AtomicLong responseDelayMillis;

    @BeforeEach
    void setUp() throws Exception {
        requestBody = new AtomicReference<>();
        authorization = new AtomicReference<>();
        requestCount = new AtomicInteger();
        responseStatus = new AtomicInteger(200);
        responseBody = new AtomicReference<>("{\"results\":[]}");
        responseDelayMillis = new AtomicLong();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/search",
                exchange -> {
                    requestCount.incrementAndGet();
                    requestBody.set(
                            new String(
                                    exchange.getRequestBody().readAllBytes(),
                                    StandardCharsets.UTF_8));
                    authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                    if (responseDelayMillis.get() > 0) {
                        try {
                            Thread.sleep(responseDelayMillis.get());
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                    byte[] body = responseBody.get().getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(responseStatus.get(), body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void sendsRequestAndMapsResults() throws Exception {
        responseBody.set(
                "{\"results\":[{\"title\":\"AgentScope\",\"url\":\"https://example.com\","
                        + "\"content\":\"agent framework\"}]}");
        TavilyWebSearchProvider provider =
                providerBuilder().apiKey("  secret-key\n").searchDepth("advanced").build();

        List<WebSearchResult> results = provider.search("agentscope", 30);

        assertEquals(1, results.size());
        assertEquals(
                new WebSearchResult("AgentScope", "https://example.com", "agent framework"),
                results.get(0));
        assertEquals("Bearer secret-key", authorization.get());
        JsonNode request = MAPPER.readTree(requestBody.get());
        assertEquals("agentscope", request.path("query").asText());
        assertEquals(20, request.path("max_results").asInt());
        assertEquals("advanced", request.path("search_depth").asText());
    }

    @ParameterizedTest(name = "maxResults={0} sends {1}")
    @CsvSource({"30, 20", "1, 1", "0, 5", "-4, 5"})
    void clampsAndDefaultsResultCount(int maxResults, int expected) throws Exception {
        providerBuilder().apiKey("key").build().search("query", maxResults);

        assertEquals(expected, MAPPER.readTree(requestBody.get()).path("max_results").asInt());
    }

    @ParameterizedTest(name = "HTTP {0} -> {1}")
    @CsvSource({
        "400, INVALID_ARGUMENT, false",
        "422, INVALID_ARGUMENT, false",
        "429, RATE_LIMITED, true",
        "500, UPSTREAM_ERROR, true"
    })
    void classifiesHttpErrors(int status, ToolErrorKind kind, boolean retriable) {
        responseStatus.set(status);
        responseBody.set("upstream failure");
        TavilyWebSearchProvider provider = providerBuilder().apiKey("key").build();

        WebSearchException error =
                assertThrows(WebSearchException.class, () -> provider.search("query", 5));

        assertEquals(kind, error.getKind());
        assertEquals("127.0.0.1", error.getScope());
        assertEquals(retriable, error.isRetriable());
        assertTrue(error.getMessage().contains(Integer.toString(status)));
        assertTrue(error.getMessage().contains("upstream failure"));
    }

    @Test
    void mapsFastRequestTimeout() {
        responseDelayMillis.set(500);
        TavilyWebSearchProvider provider =
                providerBuilder().apiKey("key").requestTimeout(Duration.ofMillis(100)).build();

        WebSearchException error =
                assertThrows(WebSearchException.class, () -> provider.search("query", 5));

        assertEquals(ToolErrorKind.TIMEOUT, error.getKind());
        assertEquals("127.0.0.1", error.getScope());
        assertTrue(error.isRetriable());
    }

    @Test
    void missingKeyFailsBeforeSendingRequest() {
        TavilyWebSearchProvider provider = providerBuilder().build();

        WebSearchException error =
                assertThrows(WebSearchException.class, () -> provider.search("query", 5));

        assertEquals(ToolErrorKind.CONFIGURATION_ERROR, error.getKind());
        assertNull(error.getScope());
        assertFalse(error.isRetriable());
        assertEquals(0, requestCount.get());
    }

    @Test
    void truncatesAndRedactsUpstreamErrorBodies() {
        responseStatus.set(500);
        responseBody.set("top-secret\n" + "x".repeat(500));
        TavilyWebSearchProvider provider = providerBuilder().apiKey("top-secret").build();

        WebSearchException error =
                assertThrows(WebSearchException.class, () -> provider.search("query", 5));

        assertFalse(error.getMessage().contains("top-secret"));
        assertTrue(error.getMessage().contains("[redacted]"));
        assertTrue(error.getMessage().length() < 450);
    }

    @Test
    void normalizesNullResultFields() {
        assertEquals(new WebSearchResult("", "", ""), new WebSearchResult(null, null, null));
    }

    @Test
    void invalidJsonDoesNotLeakKeyThroughExceptionChain() {
        responseBody.set("top-secret");
        TavilyWebSearchProvider provider = providerBuilder().apiKey("top-secret").build();

        WebSearchException error =
                assertThrows(WebSearchException.class, () -> provider.search("query", 5));

        for (Throwable current = error; current != null; current = current.getCause()) {
            assertFalse(
                    current.getMessage() != null && current.getMessage().contains("top-secret"));
        }
    }

    private TavilyWebSearchProvider.Builder providerBuilder() {
        return TavilyWebSearchProvider.builder()
                .httpClient(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build())
                .endpoint(endpoint())
                .envLookup(key -> null);
    }

    private String endpoint() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/search";
    }

    @Test
    void invalidCredentialDoesNotEscapeThroughHeaderException() {
        var provider = providerBuilder().apiKey("private\ncredential").build();
        var error = assertThrows(WebSearchException.class, () -> provider.search("q", 1));
        assertEquals(ToolErrorKind.CONFIGURATION_ERROR, error.getKind());
        assertFalse(error.getMessage().contains("private"));
        assertNull(error.getCause());
        assertEquals(0, requestCount.get());
    }

    @Test
    void rejectsMissingResultsAndSkipsInvalidRows() {
        var provider = providerBuilder().apiKey("key").build();
        responseBody.set("{}");
        assertEquals(
                ToolErrorKind.UPSTREAM_ERROR,
                assertThrows(WebSearchException.class, () -> provider.search("q", 1)).getKind());
        responseBody.set("{\"results\":[null,{},42,{\"title\":\"valid\"}]}");
        assertEquals(List.of(new WebSearchResult("valid", "", "")), provider.search("q", 1));
    }

    @Test
    void interruptionRestoresFlagWithoutLeakingTransportDetails() throws Exception {
        var client = mock(HttpClient.class);
        when(client.send(any(), any()))
                .thenThrow(new InterruptedException("Bearer private-secret"));
        var provider = providerBuilder().apiKey("private-secret").httpClient(client).build();
        try {
            var error = assertThrows(WebSearchException.class, () -> provider.search("q", 1));
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(ToolErrorKind.INTERNAL_ERROR, error.getKind());
            assertFalse(error.isRetriable());
            assertFalse(error.getMessage().contains("private-secret"));
            assertNull(error.getCause());
        } finally {
            Thread.interrupted();
        }
    }
}
