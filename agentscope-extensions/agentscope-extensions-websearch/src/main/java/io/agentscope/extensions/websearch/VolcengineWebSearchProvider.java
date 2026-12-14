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
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/** Volcengine SearchInfinity-backed web search provider. */
public final class VolcengineWebSearchProvider implements WebSearchProvider {
    public static final String DEFAULT_ENDPOINT =
            "https://open.feedcoopapi.com/search_api/web_search";
    public static final String API_KEY_ENV = "VOLCENGINE_SEARCH_API_KEY";

    private final String apiKey;
    private final HttpClient httpClient;
    private final String endpoint;
    private final Duration requestTimeout;
    private final Function<String, String> envLookup;

    public VolcengineWebSearchProvider() {
        this((String) null);
    }

    public VolcengineWebSearchProvider(String apiKey) {
        this.apiKey = apiKey;
        this.httpClient = null;
        this.endpoint = DEFAULT_ENDPOINT;
        this.requestTimeout = Duration.ofSeconds(30);
        this.envLookup = System::getenv;
    }

    private VolcengineWebSearchProvider(Builder builder) {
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
        payload.put("Query", query);
        payload.put("SearchType", "web");
        payload.put("Count", WebSearchHttpSupport.resultCount(maxResults));
        HttpResponse<String> response =
                WebSearchHttpSupport.post(
                        httpClient, endpoint, requestTimeout, key, payload, "Volcengine");
        String body = WebSearchHttpSupport.body(response);
        if (response.statusCode() != 200) {
            throw WebSearchHttpSupport.statusError(
                    "Volcengine", response.statusCode(), endpoint, body, key);
        }
        JsonNode root = WebSearchHttpSupport.readTree(body, endpoint, "Volcengine");
        JsonNode error = root.path("ResponseMetadata").path("Error");
        if (hasError(error)) {
            throw businessError(error, body, key);
        }
        JsonNode results = root.path("Result").path("WebResults");
        return WebSearchHttpSupport.mapResults(
                results,
                endpoint,
                result ->
                        new WebSearchResult(
                                result.path("Title").textValue(),
                                result.path("Url").textValue(),
                                WebSearchHttpSupport.preferredText(result, "Summary", "Snippet")));
    }

    private static boolean hasError(JsonNode error) {
        if (error == null || error.isNull() || !error.isObject()) {
            return false;
        }
        return error.path("CodeN").asLong(0) != 0
                || !error.path("Code").asText("").isBlank()
                || !error.path("Message").asText("").isBlank();
    }

    private WebSearchException businessError(JsonNode error, String body, String key) {
        String codeN = error.path("CodeN").asText("");
        String code = error.path("Code").asText("");
        String detailMessage = error.path("Message").asText("");
        String normalized = (codeN + " " + code + " " + detailMessage).toLowerCase(Locale.ROOT);
        String scope = WebSearchHttpSupport.hostScope(endpoint);
        String detail = WebSearchHttpSupport.errorBody(body, key);
        String label = code.isBlank() ? codeN : code;
        String message =
                WebSearchHttpSupport.errorBody(
                        "Volcengine API returned "
                                + (label.isBlank() ? "a business error" : label)
                                + (detail.isEmpty() ? "" : ": " + detail),
                        key);
        if ("700429".equals(codeN) || "700429".equals(code)) {
            return WebSearchException.rateLimited(scope, message);
        }
        if ("10500".equals(codeN)
                || "10501".equals(codeN)
                || "10500".equals(code)
                || "10501".equals(code)) {
            return WebSearchException.upstreamError(scope, true, message);
        }
        if ("10400".equals(codeN)
                || "10402".equals(codeN)
                || "10400".equals(code)
                || "10402".equals(code)
                || "InvalidParameter".equalsIgnoreCase(code)
                || "MissingParameter".equalsIgnoreCase(code)) {
            return WebSearchException.invalidArgument(scope, message);
        }
        if (normalized.contains("rate limit")
                || normalized.contains("rate_limit")
                || normalized.contains("rate-limit")
                || normalized.contains("throttl")
                || normalized.contains("too many")) {
            return WebSearchException.rateLimited(scope, message);
        }
        return WebSearchException.upstreamError(scope, false, message);
    }

    public static final class Factory implements WebSearchProviderFactory {
        public Factory() {}

        @Override
        public String id() {
            return "volcengine";
        }

        @Override
        public int priority() {
            return 300;
        }

        @Override
        public Optional<WebSearchProvider> resolve(
                HttpClient client, Function<String, String> envLookup) {
            String key = envLookup.apply(API_KEY_ENV);
            if (key == null || key.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(
                    VolcengineWebSearchProvider.builder()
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

        public VolcengineWebSearchProvider build() {
            return new VolcengineWebSearchProvider(this);
        }
    }
}
