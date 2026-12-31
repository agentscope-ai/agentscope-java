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
package io.agentscope.extensions.websearch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.message.ToolErrorKind;
import io.agentscope.harness.agent.tool.search.WebSearchException;
import io.agentscope.harness.agent.tool.search.WebSearchResult;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class BochaWebSearchProviderTest {
    private WebSearchTestServer server;

    @BeforeEach
    void setUp() throws Exception {
        server = new WebSearchTestServer();
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    @Test
    void sendsRequestAndMapsSummaryFallback() throws Exception {
        server.respond(
                200,
                "{\"code\":200,\"data\":{\"webPages\":{\"value\":["
                        + "{\"name\":\"first\",\"url\":\"url-1\",\"summary\":\"summary-1\"},"
                        + "{\"name\":\"second\",\"url\":\"url-2\",\"summary\":\" \","
                        + "\"snippet\":\"snippet-2\"}]}}}");
        BochaWebSearchProvider provider =
                providerBuilder().apiKey(" secret\n").freshness("oneWeek").build();

        List<WebSearchResult> results = provider.search("agentscope", 60);

        assertEquals(2, results.size());
        assertEquals("summary-1", results.get(0).snippet());
        assertEquals("snippet-2", results.get(1).snippet());
        assertEquals("Bearer secret", server.authorization());
        assertEquals("agentscope", server.requestJson().path("query").asText());
        assertTrue(server.requestJson().path("summary").asBoolean());
        assertEquals(50, server.requestJson().path("count").asInt());
        assertEquals("oneWeek", server.requestJson().path("freshness").asText());
    }

    @ParameterizedTest(name = "maxResults={0} sends {1}")
    @CsvSource({"1, 1", "60, 50", "0, 5", "-1, 5"})
    void clampsResultCount(int maxResults, int expected) throws Exception {
        server.respond(200, "{\"code\":200,\"data\":{\"webPages\":{\"value\":[]}}}");
        providerBuilder().apiKey("key").build().search("query", maxResults);
        assertEquals(expected, server.requestJson().path("count").asInt());
    }

    @ParameterizedTest(name = "business code {0} -> {1}")
    @CsvSource({
        "429, RATE_LIMITED, true",
        "400, INVALID_ARGUMENT, false",
        "401, UPSTREAM_ERROR, false",
        "402, UPSTREAM_ERROR, false",
        "500, UPSTREAM_ERROR, true"
    })
    void classifiesBusinessErrors(int code, ToolErrorKind kind, boolean retriable) {
        server.respond(200, "{\"code\":" + code + ",\"message\":\"failed\"}");
        BochaWebSearchProvider provider = providerBuilder().apiKey("key").build();

        WebSearchException error =
                assertThrows(WebSearchException.class, () -> provider.search("query", 5));

        assertEquals(kind, error.getKind());
        assertEquals("127.0.0.1", error.getScope());
        assertEquals(retriable, error.isRetriable());
    }

    @Test
    void httpErrorUsesUniformClassification() {
        server.respond(422, "invalid query");
        BochaWebSearchProvider provider = providerBuilder().apiKey("key").build();
        WebSearchException error =
                assertThrows(WebSearchException.class, () -> provider.search("query", 5));
        assertEquals(ToolErrorKind.INVALID_ARGUMENT, error.getKind());
        assertFalse(error.isRetriable());
    }

    @Test
    void missingKeyFailsBeforeRequest() {
        BochaWebSearchProvider provider = providerBuilder().build();
        WebSearchException error =
                assertThrows(WebSearchException.class, () -> provider.search("query", 5));
        assertEquals(ToolErrorKind.CONFIGURATION_ERROR, error.getKind());
        assertNull(error.getScope());
        assertEquals(0, server.requestCount());
    }

    @Test
    void mapsFastTimeout() {
        server.delay(500);
        BochaWebSearchProvider provider =
                providerBuilder().apiKey("key").requestTimeout(Duration.ofMillis(100)).build();
        WebSearchException error =
                assertThrows(WebSearchException.class, () -> provider.search("query", 5));
        assertEquals(ToolErrorKind.TIMEOUT, error.getKind());
        assertTrue(error.isRetriable());
    }

    @Test
    void redactsAndTruncatesErrorBodies() {
        server.respond(500, "secret-key\n" + "x".repeat(500));
        BochaWebSearchProvider provider = providerBuilder().apiKey("secret-key").build();
        WebSearchException error =
                assertThrows(WebSearchException.class, () -> provider.search("query", 5));
        assertFalse(error.getMessage().contains("secret-key"));
        assertTrue(error.getMessage().contains("[redacted]"));
        assertTrue(error.getMessage().length() < 450);
    }

    @Test
    void invalidJsonDoesNotLeakKeyThroughExceptionChain() {
        server.respond(200, "secret-key");
        BochaWebSearchProvider provider = providerBuilder().apiKey("secret-key").build();

        WebSearchException error =
                assertThrows(WebSearchException.class, () -> provider.search("query", 5));

        for (Throwable current = error; current != null; current = current.getCause()) {
            assertFalse(
                    current.getMessage() != null && current.getMessage().contains("secret-key"));
        }
    }

    private BochaWebSearchProvider.Builder providerBuilder() {
        return BochaWebSearchProvider.builder()
                .httpClient(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build())
                .endpoint(server.endpoint())
                .envLookup(key -> null);
    }

    @Test
    void rejectsUnrecognizedBusinessCodeEvenWithAnEmptyArray() {
        server.respond(200, "{\"code\":\"InvalidApiKey\",\"data\":{\"webPages\":{\"value\":[]}}}");
        var provider = providerBuilder().apiKey("key").build();
        var error = assertThrows(WebSearchException.class, () -> provider.search("q", 1));
        assertEquals(ToolErrorKind.UPSTREAM_ERROR, error.getKind());
        assertFalse(error.isRetriable());
    }

    @Test
    void echoedAuthorizationHeaderIsNotReported() {
        server.respond(401, "Authorization: Bearer private-secret");
        var provider =
                BochaWebSearchProvider.builder()
                        .endpoint(server.endpoint())
                        .apiKey("private-secret")
                        .build();
        var failure = assertThrows(WebSearchException.class, () -> provider.search("q", 1));
        assertFalse(failure.getMessage().contains("Authorization"));
        assertFalse(failure.getMessage().contains("Bearer"));
        assertFalse(failure.getMessage().contains("private-secret"));
    }
}
