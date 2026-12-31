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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.harness.agent.tool.WebTools;
import io.agentscope.harness.agent.tool.search.WebSearchException;
import io.agentscope.harness.agent.tool.search.WebSearchResult;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Function;

final class WebSearchHttpSupport {
    static final ObjectMapper MAPPER = new ObjectMapper();

    private WebSearchHttpSupport() {}

    static String apiKey(
            String explicitKey, Function<String, String> envLookup, String environmentKey) {
        String key = explicitKey != null ? explicitKey : envLookup.apply(environmentKey);
        if (key == null || key.isBlank()) {
            throw WebSearchException.configurationError(
                    environmentKey
                            + " is not set; configure it or inject a WebSearchProvider"
                            + " explicitly.");
        }
        return key.strip();
    }

    static String endpoint(String endpoint) {
        Objects.requireNonNull(endpoint, "endpoint");
        URI uri = URI.create(endpoint.strip());
        if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                || uri.getHost() == null) {
            throw new IllegalArgumentException("endpoint must be an absolute HTTP(S) URI");
        }
        return uri.toString();
    }

    static Duration requestTimeout(Duration timeout) {
        Objects.requireNonNull(timeout, "requestTimeout");
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("requestTimeout must be positive");
        }
        return timeout;
    }

    static int resultCount(int maxResults) {
        return maxResults <= 0 ? 5 : Math.min(maxResults, 50);
    }

    static HttpResponse<String> post(
            HttpClient client,
            String endpoint,
            Duration timeout,
            String apiKey,
            JsonNode payload,
            String provider) {
        String scope = hostScope(endpoint);
        try {
            return WebTools.sendSearchRequest(
                    client,
                    URI.create(endpoint),
                    timeout,
                    apiKey,
                    MAPPER.writeValueAsString(payload));
        } catch (JsonProcessingException e) {
            throw WebSearchException.upstreamError(
                    scope, false, provider + " request JSON processing failed");
        }
    }

    static JsonNode readTree(String body, String endpoint, String provider) {
        try {
            return MAPPER.readTree(body);
        } catch (JsonProcessingException e) {
            throw WebSearchException.upstreamError(
                    hostScope(endpoint), false, provider + " response JSON processing failed");
        }
    }

    static WebSearchException statusError(
            String provider, int status, String endpoint, String body, String apiKey) {
        String scope = hostScope(endpoint);
        String detail = errorBody(body, apiKey);
        String message =
                provider + " API returned " + status + (detail.isEmpty() ? "" : ": " + detail);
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

    static String errorBody(String body, String apiKey) {
        String value = body == null ? "" : body;
        if (value.toLowerCase(Locale.ROOT).contains("authorization")) {
            return "[redacted]";
        }
        String sanitized = value.replace(apiKey, "[redacted]");
        String normalized = sanitized.replaceAll("\\s+", " ").strip();
        return normalized.length() <= 400 ? normalized : normalized.substring(0, 400);
    }

    static String hostScope(String endpoint) {
        String host = URI.create(endpoint).getHost();
        return host == null || host.isBlank() ? null : host;
    }

    static String body(HttpResponse<String> response) {
        return response.body() == null ? "" : response.body();
    }

    static List<WebSearchResult> mapResults(
            JsonNode results, String endpoint, Function<JsonNode, WebSearchResult> mapper) {
        if (!results.isArray()) {
            throw WebSearchException.upstreamError(
                    hostScope(endpoint), false, "Invalid search result array");
        }
        List<WebSearchResult> mapped = new ArrayList<>();
        for (JsonNode result : results) {
            WebSearchResult entry = mapper.apply(result);
            if (!entry.title().isBlank() || !entry.url().isBlank() || !entry.snippet().isBlank()) {
                mapped.add(entry);
            }
        }
        if (!results.isEmpty() && mapped.isEmpty()) {
            throw WebSearchException.upstreamError(
                    hostScope(endpoint), false, "No valid search result entries");
        }
        return List.copyOf(mapped);
    }

    static String preferredText(JsonNode node, String primary, String fallback) {
        String value = node.path(primary).textValue();
        return value == null || value.isBlank() ? node.path(fallback).textValue() : value;
    }
}
