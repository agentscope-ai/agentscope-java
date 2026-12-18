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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolErrorKind;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.harness.agent.tool.WebTools;
import io.agentscope.harness.agent.tool.search.WebSearchException;
import io.agentscope.harness.agent.tool.search.WebSearchProvider;
import io.agentscope.harness.agent.tool.search.WebSearchResult;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ZhipuWebSearchProviderTest {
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
    void sendsConfiguredEngineAndMapsResults() throws Exception {
        server.respond(
                200,
                "{\"search_result\":[{\"title\":\"first\",\"link\":\"url-1\","
                        + "\"content\":\"snippet-1\"}]}");
        ZhipuWebSearchProvider provider =
                providerBuilder().apiKey(" secret\n").searchEngine("search_pro").build();

        List<WebSearchResult> results = provider.search("agentscope", 60);

        assertEquals(new WebSearchResult("first", "url-1", "snippet-1"), results.get(0));
        assertEquals("Bearer secret", server.authorization());
        assertEquals("agentscope", server.requestJson().path("search_query").asText());
        assertEquals("search_pro", server.requestJson().path("search_engine").asText());
        assertEquals(50, server.requestJson().path("count").asInt());
    }

    @Test
    void defaultEngineAndCountAreApplied() throws Exception {
        server.respond(200, "{\"search_result\":[]}");
        providerBuilder().apiKey("key").build().search("query", 0);
        assertEquals("search_std", server.requestJson().path("search_engine").asText());
        assertEquals(5, server.requestJson().path("count").asInt());
    }

    @ParameterizedTest(name = "HTTP {0}, code {1} -> {2}")
    @CsvSource({
        "429, 1113, UPSTREAM_ERROR, false",
        "200, 1302, RATE_LIMITED, true",
        "200, 1305, RATE_LIMITED, true",
        "200, 1308, RATE_LIMITED, false",
        "200, 1310, RATE_LIMITED, false",
        "429, 1308, RATE_LIMITED, false",
        "429, 1310, RATE_LIMITED, false",
        "200, 1210, INVALID_ARGUMENT, false",
        "200, 1213, INVALID_ARGUMENT, false",
        "200, 1214, INVALID_ARGUMENT, false",
        "200, 1200, UPSTREAM_ERROR, true",
        "200, 1000, UPSTREAM_ERROR, false"
    })
    void classifiesBusinessErrorsBeforeHttpStatus(
            int status, String code, ToolErrorKind kind, boolean retriable) {
        server.respond(status, "{\"error\":{\"code\":\"" + code + "\",\"message\":\"failed\"}}");
        ZhipuWebSearchProvider provider = providerBuilder().apiKey("key").build();

        WebSearchException error =
                assertThrows(WebSearchException.class, () -> provider.search("query", 5));

        assertEquals(kind, error.getKind());
        assertEquals("127.0.0.1", error.getScope());
        assertEquals(retriable, error.isRetriable());
    }

    @ParameterizedTest(name = "non-JSON HTTP {0} -> {1}")
    @CsvSource({
        "400, INVALID_ARGUMENT, false",
        "429, RATE_LIMITED, true",
        "502, UPSTREAM_ERROR, true",
        "504, TIMEOUT, true"
    })
    void nonJsonHttpErrorsUseStatusClassification(
            int status, ToolErrorKind kind, boolean retriable) {
        server.respond(status, "plain text gateway failure");
        ZhipuWebSearchProvider provider = providerBuilder().apiKey("key").build();

        WebSearchException error =
                assertThrows(WebSearchException.class, () -> provider.search("query", 5));

        assertEquals(kind, error.getKind());
        assertEquals("127.0.0.1", error.getScope());
        assertEquals(retriable, error.isRetriable());
    }

    @Test
    void businessErrorOutputIsRedactedAndBounded() {
        server.respond(
                200,
                "{\"error\":{\"code\":\"secret-key"
                        + "x".repeat(500)
                        + "\",\"message\":\"failed\"}}");
        ZhipuWebSearchProvider provider = providerBuilder().apiKey("secret-key").build();
        WebTools.WebSearchTool tool = WebTools.WebSearchTool.withProvider(provider);

        ToolResultBlock result = tool.webSearch("query", 5);
        String output = ((TextBlock) result.getOutput().get(0)).getText();

        assertFalse(output.contains("secret-key"));
        assertTrue(output.startsWith("Error: "), output);
        assertTrue(output.substring("Error: ".length()).length() <= 400, output);
    }

    @Test
    void factoryRoutesRegionalKeysToMatchingEndpoints() {
        ZhipuWebSearchProvider.Factory factory = new ZhipuWebSearchProvider.Factory();
        HttpClient client = HttpClient.newHttpClient();

        Optional<WebSearchProvider> zai =
                factory.resolve(
                        client,
                        key -> ZhipuWebSearchProvider.ZAI_API_KEY_ENV.equals(key) ? "k" : null);
        Optional<WebSearchProvider> bigModel = factory.resolve(client, key -> "k");

        assertEquals(
                ZhipuWebSearchProvider.ZAI_ENDPOINT,
                ((ZhipuWebSearchProvider) zai.orElseThrow()).endpoint());
        assertEquals(
                ZhipuWebSearchProvider.BIGMODEL_ENDPOINT,
                ((ZhipuWebSearchProvider) bigModel.orElseThrow()).endpoint());
    }

    @Test
    void missingKeyFailsBeforeRequest() {
        ZhipuWebSearchProvider provider = providerBuilder().build();
        WebSearchException error =
                assertThrows(WebSearchException.class, () -> provider.search("query", 5));
        assertEquals(ToolErrorKind.CONFIGURATION_ERROR, error.getKind());
        assertEquals(0, server.requestCount());
    }

    @Test
    void nullErrorIsSuccessful() {
        server.respond(200, "{\"error\":null,\"search_result\":[]}");
        List<WebSearchResult> results = providerBuilder().apiKey("key").build().search("query", 5);
        assertTrue(results.isEmpty());
    }

    private ZhipuWebSearchProvider.Builder providerBuilder() {
        return ZhipuWebSearchProvider.builder()
                .httpClient(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build())
                .endpoint(server.endpoint())
                .envLookup(key -> null);
    }

    @ParameterizedTest
    @CsvSource({"ZAI_SEARCH_API_KEY,search-prime", "ZHIPU_SEARCH_API_KEY,search_std"})
    void regionalFactorySendsCorrectEngine(String envName, String engine) throws Exception {
        server.respond(200, "{\"search_result\":[]}");
        HttpClient client = localClient();
        var provider =
                new ZhipuWebSearchProvider.Factory()
                        .resolve(client, key -> key.equals(envName) ? "test" : null)
                        .orElseThrow();
        provider.search("q", 1);
        assertEquals(engine, server.requestJson().path("search_engine").asText());
    }

    @Test
    void explicitZaiEndpointUsesRegionalCredentialAndHonorsEngineOverride() throws Exception {
        server.respond(200, "{\"search_result\":[]}");
        var provider =
                ZhipuWebSearchProvider.builder()
                        .httpClient(localClient())
                        .endpoint(ZhipuWebSearchProvider.ZAI_ENDPOINT)
                        .envLookup(
                                key ->
                                        ZhipuWebSearchProvider.ZAI_API_KEY_ENV.equals(key)
                                                ? "international"
                                                : "domestic")
                        .searchEngine("custom")
                        .build();
        provider.search("q", 1);
        assertEquals("Bearer international", server.authorization());
        assertEquals("custom", server.requestJson().path("search_engine").asText());
    }

    private HttpClient localClient() throws Exception {
        HttpClient client = mock(HttpClient.class);
        HttpClient local = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenAnswer(
                        invocation -> {
                            HttpRequest original = invocation.getArgument(0);
                            HttpRequest request =
                                    HttpRequest.newBuilder(original, (name, value) -> true)
                                            .uri(URI.create(server.endpoint()))
                                            .build();
                            return local.send(request, HttpResponse.BodyHandlers.ofString());
                        });
        return client;
    }
}
