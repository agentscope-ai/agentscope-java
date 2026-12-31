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
import io.agentscope.harness.agent.tool.search.WebSearchException;
import io.agentscope.harness.agent.tool.search.WebSearchProvider;
import io.agentscope.harness.agent.tool.search.WebSearchProviderFactory;
import io.agentscope.harness.agent.tool.search.WebSearchResult;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/** Bocha-backed web search provider. */
public final class BochaWebSearchProvider implements WebSearchProvider {
    public static final String DEFAULT_ENDPOINT = "https://api.bocha.cn/v1/web-search";
    public static final String API_KEY_ENV = "BOCHA_API_KEY";

    private final String apiKey;
    private final HttpClient httpClient;
    private final String endpoint;
    private final Duration requestTimeout;
    private final String freshness;
    private final Function<String, String> envLookup;

    public BochaWebSearchProvider() {
        this((String) null);
    }

    public BochaWebSearchProvider(String apiKey) {
        this.apiKey = apiKey;
        this.httpClient = null;
        this.endpoint = DEFAULT_ENDPOINT;
        this.requestTimeout = Duration.ofSeconds(30);
        this.freshness = "noLimit";
        this.envLookup = System::getenv;
    }

    private BochaWebSearchProvider(Builder builder) {
        this.apiKey = builder.apiKey;
        this.httpClient = builder.httpClient;
        this.endpoint = builder.endpoint;
        this.requestTimeout = builder.requestTimeout;
        this.freshness = builder.freshness;
        this.envLookup = builder.envLookup;
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public List<WebSearchResult> search(String query, int maxResults) {
        String key = WebSearchHttpSupport.apiKey(apiKey, envLookup, API_KEY_ENV);
        ObjectNode payload = WebSearchHttpSupport.MAPPER.createObjectNode();
        payload.put("query", query);
        payload.put("summary", true);
        payload.put("count", WebSearchHttpSupport.resultCount(maxResults));
        payload.put("freshness", freshness);
        HttpResponse<String> response =
                WebSearchHttpSupport.post(
                        httpClient, endpoint, requestTimeout, key, payload, "Bocha");
        String body = WebSearchHttpSupport.body(response);
        if (response.statusCode() != 200) {
            throw WebSearchHttpSupport.statusError(
                    "Bocha", response.statusCode(), endpoint, body, key);
        }
        JsonNode root = WebSearchHttpSupport.readTree(body, endpoint, "Bocha");
        JsonNode rawCode = root.path("code");
        int code = rawCode.isMissingNode() ? 200 : rawCode.asInt(-1);
        if (!rawCode.isMissingNode() && !Integer.toString(code).equals(rawCode.asText())) {
            throw WebSearchException.upstreamError(
                    WebSearchHttpSupport.hostScope(endpoint), false, "Invalid Bocha status code");
        }
        if (code != 200) {
            throw businessError(code, body, key);
        }
        JsonNode results = root.path("data").path("webPages").path("value");
        return WebSearchHttpSupport.mapResults(
                results,
                endpoint,
                result ->
                        new WebSearchResult(
                                result.path("name").textValue(),
                                result.path("url").textValue(),
                                WebSearchHttpSupport.preferredText(result, "summary", "snippet")));
    }

    private WebSearchException businessError(int code, String body, String key) {
        String scope = WebSearchHttpSupport.hostScope(endpoint);
        String detail = WebSearchHttpSupport.errorBody(body, key);
        String message =
                "Bocha API returned code " + code + (detail.isEmpty() ? "" : ": " + detail);
        if (code == 429) {
            return WebSearchException.rateLimited(scope, message);
        }
        if (code == 400 || code == 422) {
            return WebSearchException.invalidArgument(scope, message);
        }
        return WebSearchException.upstreamError(scope, code >= 500, message);
    }

    public static final class Factory implements WebSearchProviderFactory {
        public Factory() {}

        @Override
        public String id() {
            return "bocha";
        }

        @Override
        public int priority() {
            return 200;
        }

        @Override
        public Optional<WebSearchProvider> resolve(
                HttpClient client, Function<String, String> envLookup) {
            String key = envLookup.apply(API_KEY_ENV);
            if (key == null || key.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(
                    BochaWebSearchProvider.builder()
                            .apiKey(key)
                            .httpClient(client)
                            .envLookup(envLookup)
                            .build());
        }
    }

    public static final class Builder {
        private String apiKey;
        private HttpClient httpClient;
        private String endpoint = DEFAULT_ENDPOINT;
        private Duration requestTimeout = Duration.ofSeconds(30);
        private String freshness = "noLimit";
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

        public Builder freshness(String freshness) {
            this.freshness = Objects.requireNonNull(freshness, "freshness");
            return this;
        }

        Builder envLookup(Function<String, String> envLookup) {
            this.envLookup = Objects.requireNonNull(envLookup, "envLookup");
            return this;
        }

        public BochaWebSearchProvider build() {
            return new BochaWebSearchProvider(this);
        }
    }
}
