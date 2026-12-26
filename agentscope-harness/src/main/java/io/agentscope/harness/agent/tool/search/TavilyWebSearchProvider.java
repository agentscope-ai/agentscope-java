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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.harness.agent.tool.WebTools;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Function;

/** Tavily-backed web search provider. */
public final class TavilyWebSearchProvider implements WebSearchProvider {
    public static final String DEFAULT_ENDPOINT = "https://api.tavily.com/search";
    public static final String API_KEY_ENV = "TAVILY_API_KEY";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String apiKey;
    private final HttpClient httpClient;
    private final String endpoint;
    private final Duration requestTimeout;
    private final String searchDepth;
    private final Function<String, String> envLookup;

    public TavilyWebSearchProvider() {
        this((String) null);
    }

    public TavilyWebSearchProvider(String apiKey) {
        this(apiKey, null, DEFAULT_ENDPOINT, Duration.ofSeconds(30), "basic", System::getenv);
    }

    private TavilyWebSearchProvider(Builder builder) {
        this(
                builder.apiKey,
                builder.httpClient,
                builder.endpoint,
                builder.requestTimeout,
                builder.searchDepth,
                builder.envLookup);
    }

    private TavilyWebSearchProvider(
            String apiKey,
            HttpClient httpClient,
            String endpoint,
            Duration requestTimeout,
            String searchDepth,
            Function<String, String> envLookup) {
        this.apiKey = apiKey;
        this.httpClient = httpClient;
        this.endpoint = endpoint;
        this.requestTimeout = requestTimeout;
        this.searchDepth = searchDepth;
        this.envLookup = envLookup;
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public List<WebSearchResult> search(String query, int maxResults) {
        String key = apiKey != null ? apiKey : envLookup.apply(API_KEY_ENV);
        if (key == null || key.isBlank()) {
            throw WebSearchException.configurationError(
                    API_KEY_ENV + " is not set; configure it or inject a WebSearchProvider.");
        }
        key = key.strip();
        String scope = hostScope(endpoint);
        int limit = maxResults <= 0 ? 5 : Math.min(maxResults, 20);
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("query", query);
        payload.put("max_results", limit);
        payload.put("search_depth", searchDepth);
        try {
            HttpResponse<String> response =
                    WebTools.sendSearchRequest(
                            httpClient,
                            URI.create(endpoint),
                            requestTimeout,
                            key,
                            MAPPER.writeValueAsString(payload));
            String body = response.body() == null ? "" : response.body();
            if (response.statusCode() != 200) {
                throw statusError(response.statusCode(), scope, responseBody(body, key));
            }
            JsonNode root = MAPPER.readTree(body);
            JsonNode results = root.path("results");
            if (!results.isArray()) {
                throw WebSearchException.upstreamError(
                        scope, false, "Invalid Tavily search results");
            }
            List<WebSearchResult> mapped = new ArrayList<>();
            for (JsonNode result : results) {
                String title = result.path("title").textValue();
                String url = result.path("url").textValue();
                String snippet = result.path("content").textValue();
                WebSearchResult entry = new WebSearchResult(title, url, snippet);
                if (!entry.title().isBlank()
                        || !entry.url().isBlank()
                        || !entry.snippet().isBlank()) {
                    mapped.add(entry);
                }
            }
            if (!results.isEmpty() && mapped.isEmpty()) {
                throw WebSearchException.upstreamError(
                        scope, false, "Invalid Tavily search results");
            }
            return List.copyOf(mapped);
        } catch (JsonProcessingException e) {
            throw WebSearchException.upstreamError(
                    scope, false, "Tavily search JSON processing failed");
        }
    }

    private static WebSearchException statusError(int status, String scope, String body) {
        String message = "Tavily API returned " + status + (body.isEmpty() ? "" : ": " + body);
        if (status == 429) {
            return WebSearchException.rateLimited(scope, message);
        }
        if (status == 408 || status == 504) {
            return WebSearchException.timeout(scope, message);
        }
        if (status == 400 || status == 422) {
            return WebSearchException.invalidArgument(scope, message);
        }
        return WebSearchException.upstreamError(scope, status >= 500, message);
    }

    private static String responseBody(String body, String key) {
        if (body.toLowerCase(Locale.ROOT).contains("authorization")) {
            return "[redacted]";
        }
        String sanitized = body.replace(key, "[redacted]");
        String normalized = sanitized.replaceAll("\\s+", " ").strip();
        return normalized.length() <= 400 ? normalized : normalized.substring(0, 400);
    }

    private static String hostScope(String endpoint) {
        String host = URI.create(endpoint).getHost();
        return host == null || host.isBlank() ? null : host;
    }

    public static final class Builder {
        private String apiKey;
        private HttpClient httpClient;
        private String endpoint = DEFAULT_ENDPOINT;
        private Duration requestTimeout = Duration.ofSeconds(30);
        private String searchDepth = "basic";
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
            Objects.requireNonNull(endpoint, "endpoint");
            URI uri = URI.create(endpoint.strip());
            if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                    || uri.getHost() == null) {
                throw new IllegalArgumentException("endpoint must be an absolute HTTP(S) URI");
            }
            this.endpoint = uri.toString();
            return this;
        }

        public Builder requestTimeout(Duration requestTimeout) {
            Objects.requireNonNull(requestTimeout, "requestTimeout");
            if (requestTimeout.isZero() || requestTimeout.isNegative()) {
                throw new IllegalArgumentException("requestTimeout must be positive");
            }
            this.requestTimeout = requestTimeout;
            return this;
        }

        public Builder searchDepth(String searchDepth) {
            this.searchDepth = Objects.requireNonNull(searchDepth, "searchDepth");
            return this;
        }

        Builder envLookup(Function<String, String> envLookup) {
            this.envLookup = Objects.requireNonNull(envLookup, "envLookup");
            return this;
        }

        public TavilyWebSearchProvider build() {
            return new TavilyWebSearchProvider(this);
        }
    }
}
