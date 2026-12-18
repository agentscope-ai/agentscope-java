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

import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolErrorKind;
import io.agentscope.harness.agent.tool.WebTools;
import io.agentscope.harness.agent.tool.search.WebSearchException;
import io.agentscope.harness.agent.tool.search.WebSearchResult;
import java.net.http.HttpClient;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DeepSeekWebSearchProviderTest {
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
                "{\"results\":["
                        + "{\"title\":\"first\",\"url\":\"url-1\",\"summary\":\"summary-1\"},"
                        + "{\"title\":\"second\",\"url\":\"url-2\",\"summary\":\" \","
                        + "\"snippet\":\"snippet-2\"}]}");
        DeepSeekWebSearchProvider provider = providerBuilder().apiKey(" secret\n").build();

        List<WebSearchResult> results = provider.search("agentscope", 60);

        assertEquals(2, results.size());
        assertEquals("summary-1", results.get(0).snippet());
        assertEquals("snippet-2", results.get(1).snippet());
        assertEquals("Bearer secret", server.authorization());
        assertEquals("agentscope", server.requestJson().path("query").asText());
        assertEquals(50, server.requestJson().path("count").asInt());
        assertFalse(server.requestJson().path("need_content").asBoolean());
    }

    @Test
    void nonPositiveCountUsesDefaultFive() throws Exception {
        server.respond(200, "{\"results\":[]}");
        providerBuilder().apiKey("key").build().search("query", 0);
        assertEquals(5, server.requestJson().path("count").asInt());
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 422})
    void mapsInvalidRequestStatuses(int status) {
        server.respond(status, "invalid query");
        DeepSeekWebSearchProvider provider = providerBuilder().apiKey("key").build();

        WebSearchException error =
                assertThrows(WebSearchException.class, () -> provider.search("query", 5));

        assertEquals(ToolErrorKind.INVALID_ARGUMENT, error.getKind());
        assertEquals("127.0.0.1", error.getScope());
        assertFalse(error.isRetriable());
        assertTrue(error.getMessage().contains("invalid query"));
    }

    @Test
    void missingKeyFailsBeforeRequest() {
        DeepSeekWebSearchProvider provider = providerBuilder().build();
        WebSearchException error =
                assertThrows(WebSearchException.class, () -> provider.search("query", 5));
        assertEquals(ToolErrorKind.CONFIGURATION_ERROR, error.getKind());
        assertEquals(0, server.requestCount());
    }

    private DeepSeekWebSearchProvider.Builder providerBuilder() {
        return DeepSeekWebSearchProvider.builder()
                .httpClient(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build())
                .endpoint(server.endpoint())
                .envLookup(key -> null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "{}", "{\"results\":{}}", "{\"results\":[null,{},42]}"})
    void invalidEnvelopeDoesNotLookLikeAnEmptySearch(String body) {
        server.respond(200, body);
        var provider = providerBuilder().apiKey("key").build();
        var error = assertThrows(WebSearchException.class, () -> provider.search("q", 1));
        assertEquals(ToolErrorKind.UPSTREAM_ERROR, error.getKind());
        assertEquals("127.0.0.1", error.getScope());
        assertFalse(error.isRetriable());
    }

    @Test
    void badRowsDoNotUseUpTheToolLimit() {
        server.respond(200, "{\"results\":[null,{},false,{\"title\":\"valid\"}]}");
        var provider = providerBuilder().apiKey("key").build();
        var result = WebTools.WebSearchTool.withProvider(provider).webSearch("q", 1);
        assertEquals("1. valid", ((TextBlock) result.getOutput().get(0)).getText());
    }
}
