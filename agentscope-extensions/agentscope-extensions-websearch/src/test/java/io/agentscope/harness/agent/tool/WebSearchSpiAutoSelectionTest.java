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
package io.agentscope.harness.agent.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolErrorKind;
import io.agentscope.core.message.ToolErrorMetadata;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.harness.agent.tool.search.WebSearchProviderFactory;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class WebSearchSpiAutoSelectionTest {
    private final AtomicReference<HttpRequest> lastRequest = new AtomicReference<>();

    @Test
    void discoversAllProvidersInPriorityOrder() {
        List<String> ids =
                WebSearchProviderResolver.discoverFactories().stream()
                        .map(WebSearchProviderFactory::id)
                        .toList();

        assertEquals(List.of("tavily", "bocha", "volcengine", "deepseek", "zhipu"), ids);
    }

    @ParameterizedTest(name = "{0} selects {1}")
    @CsvSource({
        "TAVILY_API_KEY, tavily, api.tavily.com",
        "BOCHA_API_KEY, bocha, api.bocha.cn",
        "VOLCENGINE_SEARCH_API_KEY, volcengine, open.feedcoopapi.com",
        "DEEPSEEK_SEARCH_API_KEY, deepseek, api.deepseek.com",
        "ZHIPU_SEARCH_API_KEY, zhipu, open.bigmodel.cn"
    })
    void webSearchDelegatesToDiscoveredProvider(
            String environmentKey, String expectedTitle, String expectedHost) throws Exception {
        WebTools.WebSearchTool tool =
                new WebTools.WebSearchTool(
                        mockClient(), key -> environmentKey.equals(key) ? "key" : null);

        ToolResultBlock result = tool.webSearch("agentscope", 5);

        assertSuccessContains(result, expectedTitle);
        assertEquals(expectedHost, lastRequest.get().uri().getHost());
    }

    @Test
    void tavilyWinsWhenAllDedicatedKeysAreConfigured() throws Exception {
        WebTools.WebSearchTool tool = new WebTools.WebSearchTool(mockClient(), key -> "key");

        ToolResultBlock result = tool.webSearch("agentscope", 5);

        assertSuccessContains(result, "tavily");
        assertEquals("api.tavily.com", lastRequest.get().uri().getHost());
    }

    @Test
    void zaiKeySelectsInternationalEndpoint() throws Exception {
        WebTools.WebSearchTool tool =
                new WebTools.WebSearchTool(
                        mockClient(), key -> "ZAI_SEARCH_API_KEY".equals(key) ? "key" : null);

        ToolResultBlock result = tool.webSearch("agentscope", 5);

        assertSuccessContains(result, "zhipu");
        assertEquals("api.z.ai", lastRequest.get().uri().getHost());
    }

    @Test
    void bigModelKeyWinsOverZaiKey() throws Exception {
        WebTools.WebSearchTool tool =
                new WebTools.WebSearchTool(
                        mockClient(),
                        key ->
                                ("ZHIPU_SEARCH_API_KEY".equals(key)
                                                || "ZAI_SEARCH_API_KEY".equals(key))
                                        ? "key"
                                        : null);

        ToolResultBlock result = tool.webSearch("agentscope", 5);

        assertSuccessContains(result, "zhipu");
        assertEquals("open.bigmodel.cn", lastRequest.get().uri().getHost());
    }

    @Test
    void sharedLlmKeysAreIgnored() throws Exception {
        List<String> sharedKeys =
                List.of("DEEPSEEK_API_KEY", "ZHIPU_API_KEY", "ZAI_API_KEY", "VOLCENGINE_API_KEY");
        WebTools.WebSearchTool tool =
                new WebTools.WebSearchTool(
                        mockClient(), key -> sharedKeys.contains(key) ? "key" : null);

        ToolResultBlock result = tool.webSearch("agentscope", 5);

        assertEquals(ToolResultState.ERROR, result.getState());
        assertEquals(
                ToolErrorKind.CONFIGURATION_ERROR.getValue(),
                result.getMetadata().get(ToolErrorMetadata.METADATA_ERROR_KIND));
        assertNull(result.getMetadata().get(ToolErrorMetadata.METADATA_ERROR_SCOPE));
        assertNull(lastRequest.get());
    }

    private HttpClient mockClient() throws Exception {
        HttpClient client = mock(HttpClient.class);
        when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenAnswer(
                        invocation -> {
                            HttpRequest request = invocation.getArgument(0);
                            lastRequest.set(request);
                            HttpResponse<String> response = mock(HttpResponse.class);
                            when(response.statusCode()).thenReturn(200);
                            when(response.body()).thenReturn(responseBody(request.uri().getHost()));
                            return response;
                        });
        return client;
    }

    private static String responseBody(String host) {
        if (host.contains("tavily")) {
            return "{\"results\":[{\"title\":\"tavily\",\"url\":\"url\",\"content\":\"snippet\"}]}";
        }
        if (host.contains("bocha")) {
            return "{\"code\":200,\"data\":{\"webPages\":{\"value\":["
                    + "{\"name\":\"bocha\",\"url\":\"url\",\"summary\":\"snippet\"}]}}}";
        }
        if (host.contains("feedcoop")) {
            return "{\"Result\":{\"WebResults\":["
                    + "{\"Title\":\"volcengine\",\"Url\":\"url\",\"Summary\":\"snippet\"}]}}";
        }
        if (host.contains("deepseek")) {
            return "{\"results\":[{\"title\":\"deepseek\",\"url\":\"url\",\"summary\":\"snippet\"}]}";
        }
        if (host.contains("bigmodel") || host.contains("z.ai")) {
            return "{\"search_result\":[{\"title\":\"zhipu\",\"link\":\"url\",\"content\":\"snippet\"}]}";
        }
        throw new AssertionError("Unexpected host: " + host);
    }

    private static void assertSuccessContains(ToolResultBlock result, String expected) {
        assertEquals(ToolResultState.SUCCESS, result.getState());
        String text = ((TextBlock) result.getOutput().get(0)).getText();
        assertTrue(text.contains(expected), text);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "TAVILY_API_KEY",
                "BOCHA_API_KEY",
                "VOLCENGINE_SEARCH_API_KEY",
                "DEEPSEEK_SEARCH_API_KEY",
                "ZHIPU_SEARCH_API_KEY",
                "ZAI_SEARCH_API_KEY"
            })
    void rejectsMalformedKeyBeforeSending(String name) throws Exception {
        var tool =
                new WebTools.WebSearchTool(
                        mockClient(),
                        key -> name.equals(key) ? "first-secret\nsecond-secret" : null);
        var result = tool.webSearch("q", 1);
        assertEquals(ToolResultState.ERROR, result.getState());
        assertEquals(
                ToolErrorKind.CONFIGURATION_ERROR.getValue(),
                result.getMetadata().get(ToolErrorMetadata.METADATA_ERROR_KIND));
        String message = ((TextBlock) result.getOutput().get(0)).getText();
        assertFalse(message.contains("secret") || message.contains("Bearer"));
        assertNull(lastRequest.get());
    }
}
