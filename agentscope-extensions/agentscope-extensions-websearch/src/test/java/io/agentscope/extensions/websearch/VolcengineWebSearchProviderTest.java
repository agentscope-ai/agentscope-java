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
import io.agentscope.core.message.ToolResultBlock;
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

class VolcengineWebSearchProviderTest {
    private WebSearchTestServer server;

    @BeforeEach
    void setUp() throws Exception {
        server = new WebSearchTestServer();
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"{}", "{\"Error\":null}", "{\"Error\":{\"Code\":\"\",\"Message\":\"\"}}"})
    void ignoresAbsentNullAndEmptyErrors(String metadata) throws Exception {
        server.respond(
                200,
                "{\"ResponseMetadata\":"
                        + metadata
                        + ",\"Result\":{\"WebResults\":["
                        + "{\"Title\":\"first\",\"Url\":\"url-1\",\"Summary\":\"summary-1\"},"
                        + "{\"Title\":\"second\",\"Url\":\"url-2\",\"Summary\":\"\","
                        + "\"Snippet\":\"snippet-2\"}]}}");
        VolcengineWebSearchProvider provider = providerBuilder().apiKey(" secret\n").build();

        List<WebSearchResult> results = provider.search("agentscope", 60);

        assertEquals(2, results.size());
        assertEquals("summary-1", results.get(0).snippet());
        assertEquals("snippet-2", results.get(1).snippet());
        assertEquals("Bearer secret", server.authorization());
        assertEquals("agentscope", server.requestJson().path("Query").asText());
        assertEquals("web", server.requestJson().path("SearchType").asText());
        assertEquals(50, server.requestJson().path("Count").asInt());
        assertFalse(server.requestJson().has("NeedSummary"));
    }

    @Test
    void numericCodeNAuthorizationErrorIsNotRetriable() {
        assertBusinessError(
                "{\"CodeN\":10403,\"Message\":\"denied\"}", ToolErrorKind.UPSTREAM_ERROR, false);
    }

    @Test
    void numericCodeNRateLimitIsRetriable() {
        assertBusinessError(
                "{\"CodeN\":700429,\"Message\":\"rate limited\"}",
                ToolErrorKind.RATE_LIMITED,
                true);
    }

    @Test
    void stringCodeInvalidParameterIsInvalidArgument() {
        assertBusinessError(
                "{\"Code\":\"InvalidParameter\",\"Message\":\"bad query\"}",
                ToolErrorKind.INVALID_ARGUMENT,
                false);
    }

    @Test
    void stringRateLimitCodeIsRecognized() {
        assertBusinessError("{\"Code\":\"700429\"}", ToolErrorKind.RATE_LIMITED, true);
    }

    @Test
    void invalidParameterWinsOverOrdinaryRateWord() {
        assertBusinessError(
                "{\"Code\":\"InvalidParameter\",\"Message\":\"accuracy rate is invalid\"}",
                ToolErrorKind.INVALID_ARGUMENT,
                false);
    }

    @Test
    void businessErrorOutputIsRedactedAndBounded() {
        server.respond(
                200,
                "{\"ResponseMetadata\":{\"Error\":{\"Code\":\"secret-key"
                        + "x".repeat(500)
                        + "\",\"Message\":\"failed\"}}}");
        VolcengineWebSearchProvider provider = providerBuilder().apiKey("secret-key").build();
        WebTools.WebSearchTool tool = WebTools.WebSearchTool.withProvider(provider);

        ToolResultBlock result = tool.webSearch("query", 5);
        String output = ((TextBlock) result.getOutput().get(0)).getText();

        assertFalse(output.contains("secret-key"));
        assertTrue(output.startsWith("Error: "), output);
        assertTrue(output.substring("Error: ".length()).length() <= 400, output);
    }

    @Test
    void missingKeyFailsBeforeRequest() {
        VolcengineWebSearchProvider provider = providerBuilder().build();
        WebSearchException error =
                assertThrows(WebSearchException.class, () -> provider.search("query", 5));
        assertEquals(ToolErrorKind.CONFIGURATION_ERROR, error.getKind());
        assertEquals(0, server.requestCount());
    }

    private void assertBusinessError(
            String errorJson, ToolErrorKind expectedKind, boolean expectedRetriable) {
        server.respond(200, "{\"ResponseMetadata\":{\"Error\":" + errorJson + "}}");
        VolcengineWebSearchProvider provider = providerBuilder().apiKey("key").build();

        WebSearchException error =
                assertThrows(WebSearchException.class, () -> provider.search("query", 5));

        assertEquals(expectedKind, error.getKind());
        assertEquals("127.0.0.1", error.getScope());
        assertEquals(expectedRetriable, error.isRetriable());
    }

    private VolcengineWebSearchProvider.Builder providerBuilder() {
        return VolcengineWebSearchProvider.builder()
                .httpClient(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build())
                .endpoint(server.endpoint())
                .envLookup(key -> null);
    }

    @ParameterizedTest
    @ValueSource(ints = {10400, 10402, 10500, 10501})
    void classifiesDocumentedCodes(int code) {
        boolean temporary = code >= 10500;
        ToolErrorKind kind =
                temporary ? ToolErrorKind.UPSTREAM_ERROR : ToolErrorKind.INVALID_ARGUMENT;
        assertBusinessError("{\"CodeN\":" + code + "}", kind, temporary);
        assertBusinessError("{\"Code\":\"" + code + "\"}", kind, temporary);
    }
}
