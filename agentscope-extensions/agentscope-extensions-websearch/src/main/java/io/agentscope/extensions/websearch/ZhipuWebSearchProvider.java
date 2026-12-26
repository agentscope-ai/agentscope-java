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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.message.ToolErrorKind;
import io.agentscope.harness.agent.tool.search.WebSearchException;
import io.agentscope.harness.agent.tool.search.WebSearchProvider;
import io.agentscope.harness.agent.tool.search.WebSearchProviderFactory;
import io.agentscope.harness.agent.tool.search.WebSearchResult;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/** Zhipu BigModel and Z.AI web search provider. */
public final class ZhipuWebSearchProvider implements WebSearchProvider {
    public static final String BIGMODEL_ENDPOINT =
            "https://open.bigmodel.cn/api/paas/v4/web_search";
    public static final String ZAI_ENDPOINT = "https://api.z.ai/api/paas/v4/web_search";
    public static final String DEFAULT_ENDPOINT = BIGMODEL_ENDPOINT;
    public static final String API_KEY_ENV = "ZHIPU_SEARCH_API_KEY";
    public static final String ZAI_API_KEY_ENV = "ZAI_SEARCH_API_KEY";

    private final String apiKey;
    private final String keyEnvironment;
    private final HttpClient httpClient;
    private final String endpoint;
    private final Duration requestTimeout;
    private final String searchEngine;
    private final Function<String, String> envLookup;

    public ZhipuWebSearchProvider() {
        this((String) null);
    }

    public ZhipuWebSearchProvider(String apiKey) {
        this(builder().apiKey(apiKey));
    }

    private ZhipuWebSearchProvider(Builder builder) {
        this.apiKey = builder.apiKey;
        this.httpClient = builder.httpClient;
        this.endpoint = builder.endpoint;
        this.requestTimeout = builder.requestTimeout;
        boolean international = "api.z.ai".equalsIgnoreCase(URI.create(endpoint).getHost());
        this.keyEnvironment = international ? ZAI_API_KEY_ENV : API_KEY_ENV;
        this.searchEngine =
                Objects.requireNonNullElse(
                        builder.searchEngine, international ? "search-prime" : "search_std");
        this.envLookup = builder.envLookup;
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public List<WebSearchResult> search(String query, int maxResults) {
        String key = WebSearchHttpSupport.apiKey(apiKey, envLookup, keyEnvironment);
        ObjectNode payload = WebSearchHttpSupport.MAPPER.createObjectNode();
        payload.put("search_query", query);
        payload.put("search_engine", searchEngine);
        payload.put("count", WebSearchHttpSupport.resultCount(maxResults));
        HttpResponse<String> response =
                WebSearchHttpSupport.post(
                        httpClient, endpoint, requestTimeout, key, payload, "Zhipu");
        String body = WebSearchHttpSupport.body(response);
        int status = response.statusCode();
        JsonNode root;
        try {
            root = WebSearchHttpSupport.readTree(body, endpoint, "Zhipu");
        } catch (WebSearchException e) {
            if (status != 200) {
                throw WebSearchHttpSupport.statusError("Zhipu", status, endpoint, body, key);
            }
            throw e;
        }
        JsonNode error = root.path("error");
        if (hasError(error)) {
            throw businessError(status, error, body, key);
        }
        if (status != 200) {
            throw WebSearchHttpSupport.statusError("Zhipu", status, endpoint, body, key);
        }
        JsonNode results = root.path("search_result");
        return WebSearchHttpSupport.mapResults(
                results,
                endpoint,
                result ->
                        new WebSearchResult(
                                result.path("title").textValue(),
                                result.path("link").textValue(),
                                result.path("content").textValue()));
    }

    private static boolean hasError(JsonNode error) {
        if (error == null || error.isNull()) {
            return false;
        }
        return error.isObject() ? !error.isEmpty() : !error.asText("").isBlank();
    }

    private WebSearchException businessError(int status, JsonNode error, String body, String key) {
        String code = error.path("code").asText("");
        String scope = WebSearchHttpSupport.hostScope(endpoint);
        String detail = WebSearchHttpSupport.errorBody(body, key);
        String message =
                WebSearchHttpSupport.errorBody(
                        "Zhipu API returned error code "
                                + (code.isBlank() ? "unknown" : code)
                                + (detail.isEmpty() ? "" : ": " + detail),
                        key);
        if ("1113".equals(code)) {
            return WebSearchException.upstreamError(scope, false, message);
        }
        if ("1308".equals(code) || "1310".equals(code)) {
            return new WebSearchException(ToolErrorKind.RATE_LIMITED, scope, false, message);
        }
        if ("1302".equals(code) || "1305".equals(code)) {
            return WebSearchException.rateLimited(scope, message);
        }
        if ("1210".equals(code) || "1213".equals(code) || "1214".equals(code)) {
            return WebSearchException.invalidArgument(scope, message);
        }
        if ("1200".equals(code) || "1234".equals(code)) {
            return WebSearchException.upstreamError(scope, true, message);
        }
        if ("1000".equals(code)
                || "1001".equals(code)
                || "1003".equals(code)
                || "1220".equals(code)
                || "1301".equals(code)) {
            return WebSearchException.upstreamError(scope, false, message);
        }
        if (status != 200) {
            return WebSearchHttpSupport.statusError("Zhipu", status, endpoint, body, key);
        }
        return WebSearchException.upstreamError(scope, false, message);
    }

    String endpoint() {
        return endpoint;
    }

    public static final class Factory implements WebSearchProviderFactory {
        public Factory() {}

        @Override
        public String id() {
            return "zhipu";
        }

        @Override
        public int priority() {
            return 500;
        }

        @Override
        public Optional<WebSearchProvider> resolve(
                HttpClient client, Function<String, String> envLookup) {
            String key = envLookup.apply(API_KEY_ENV);
            String endpoint = BIGMODEL_ENDPOINT;
            if (key == null || key.isBlank()) {
                key = envLookup.apply(ZAI_API_KEY_ENV);
                endpoint = ZAI_ENDPOINT;
            }
            if (key == null || key.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(
                    ZhipuWebSearchProvider.builder()
                            .apiKey(key)
                            .httpClient(client)
                            .endpoint(endpoint)
                            .envLookup(envLookup)
                            .build());
        }
    }

    public static final class Builder {
        private String apiKey;
        private HttpClient httpClient;
        private String endpoint = DEFAULT_ENDPOINT;
        private Duration requestTimeout = Duration.ofSeconds(30);
        private String searchEngine;
        private Function<String, String> envLookup = System::getenv;

        private Builder() {}

        public Builder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        public Builder httpClient(HttpClient httpClient) {
            this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
            return this;
        }

        public Builder endpoint(String endpoint) {
            this.endpoint = WebSearchHttpSupport.endpoint(endpoint);
            return this;
        }

        public Builder requestTimeout(Duration requestTimeout) {
            this.requestTimeout = WebSearchHttpSupport.requestTimeout(requestTimeout);
            return this;
        }

        public Builder searchEngine(String searchEngine) {
            this.searchEngine = Objects.requireNonNull(searchEngine, "searchEngine");
            return this;
        }

        Builder envLookup(Function<String, String> envLookup) {
            this.envLookup = Objects.requireNonNull(envLookup, "envLookup");
            return this;
        }

        public ZhipuWebSearchProvider build() {
            return new ZhipuWebSearchProvider(this);
        }
    }
}
