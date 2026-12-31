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

/** DeepSeek-backed web search provider. */
public final class DeepSeekWebSearchProvider implements WebSearchProvider {
    public static final String DEFAULT_ENDPOINT = "https://api.deepseek.com/v1/tools/search";
    public static final String API_KEY_ENV = "DEEPSEEK_SEARCH_API_KEY";

    private final String apiKey;
    private final HttpClient httpClient;
    private final String endpoint;
    private final Duration requestTimeout;
    private final Function<String, String> envLookup;

    public DeepSeekWebSearchProvider() {
        this((String) null);
    }

    public DeepSeekWebSearchProvider(String apiKey) {
        this.apiKey = apiKey;
        this.httpClient = null;
        this.endpoint = DEFAULT_ENDPOINT;
        this.requestTimeout = Duration.ofSeconds(30);
        this.envLookup = System::getenv;
    }

    private DeepSeekWebSearchProvider(Builder builder) {
        this.apiKey = builder.apiKey;
        this.httpClient = builder.httpClient;
        this.endpoint = builder.endpoint;
        this.requestTimeout = builder.requestTimeout;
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
        payload.put("count", WebSearchHttpSupport.resultCount(maxResults));
        payload.put("need_content", false);
        HttpResponse<String> response =
                WebSearchHttpSupport.post(
                        httpClient, endpoint, requestTimeout, key, payload, "DeepSeek");
        String body = WebSearchHttpSupport.body(response);
        if (response.statusCode() != 200) {
            throw WebSearchHttpSupport.statusError(
                    "DeepSeek", response.statusCode(), endpoint, body, key);
        }
        JsonNode root = WebSearchHttpSupport.readTree(body, endpoint, "DeepSeek");
        JsonNode results = root.path("results");
        return WebSearchHttpSupport.mapResults(
                results,
                endpoint,
                result ->
                        new WebSearchResult(
                                result.path("title").textValue(),
                                result.path("url").textValue(),
                                WebSearchHttpSupport.preferredText(result, "summary", "snippet")));
    }

    public static final class Factory implements WebSearchProviderFactory {
        public Factory() {}

        @Override
        public String id() {
            return "deepseek";
        }

        @Override
        public int priority() {
            return 400;
        }

        @Override
        public Optional<WebSearchProvider> resolve(
                HttpClient client, Function<String, String> envLookup) {
            String key = envLookup.apply(API_KEY_ENV);
            if (key == null || key.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(
                    DeepSeekWebSearchProvider.builder()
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

        Builder envLookup(Function<String, String> envLookup) {
            this.envLookup = Objects.requireNonNull(envLookup, "envLookup");
            return this;
        }

        public DeepSeekWebSearchProvider build() {
            return new DeepSeekWebSearchProvider(this);
        }
    }
}
