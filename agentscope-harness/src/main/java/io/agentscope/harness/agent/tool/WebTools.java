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

import com.fasterxml.jackson.core.JsonProcessingException;
import io.agentscope.core.message.ToolErrorKind;
import io.agentscope.core.message.ToolErrorMetadata;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.harness.agent.tool.search.WebSearchException;
import io.agentscope.harness.agent.tool.search.WebSearchProvider;
import io.agentscope.harness.agent.tool.search.WebSearchProviderFactory;
import io.agentscope.harness.agent.tool.search.WebSearchResult;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Builtin web tools ({@code web_fetch}, {@code web_search}) for Managed Agents / Harness.
 *
 * <p>{@code web_search} delegates to an explicitly injected provider or lazily selects a
 * service-loaded provider from dedicated search credentials.
 */
public final class WebTools {

    private WebTools() {}

    /**
     * Default client for the built-in web tools. Uses the JDK's default version negotiation
     * (HTTP/2 preferred, transparently falling back to HTTP/1.1 when the server does not support
     * it). If a target server misbehaves under HTTP/2 negotiation and returns empty responses
     * (e.g. {@code HTTP/1.1 header parser received no bytes}, see issue #3101), inject an
     * HTTP/1.1-only client via the {@code WebFetchTool(HttpClient)} / {@code WebSearchTool(HttpClient)}
     * constructors or {@code HarnessAgent.Builder#webHttpClient(HttpClient)}.
     *
     * <p>Shared across all default-constructed instances: every {@code new WebFetchTool()} /
     * {@code new WebSearchTool()} used to allocate its own {@link HttpClient}, and on Java
     * 17&ndash;20 those clients cannot be closed (no {@code close()} until 21) — repeated agent
     * builds therefore accumulated live clients with their selector/executor threads, which
     * surfaced as the long-running-process memory leak in #3771's MAT report and #3714. One
     * process-wide client makes repeated builds idempotent; its lifecycle intentionally matches
     * the process. Caller-supplied clients are untouched.
     */
    private static final HttpClient SHARED_DEFAULT_CLIENT = createDefaultHttpClient();

    static HttpClient createDefaultHttpClient() {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
    }

    /** The shared default client (see {@link #SHARED_DEFAULT_CLIENT}). */
    static HttpClient sharedDefaultHttpClient() {
        return SHARED_DEFAULT_CLIENT;
    }

    /**
     * Sends a JSON search request using a borrowed client, or the shared client when null.
     * Neither client is closed by this method.
     */
    public static HttpResponse<String> sendSearchRequest(
            HttpClient client, URI endpoint, Duration timeout, String apiKey, String json) {
        // JDK 的非法请求头异常会包含完整的值，必须先校验凭证。
        if (apiKey == null
                || apiKey.isEmpty()
                || apiKey.chars().anyMatch(c -> c <= 32 || c >= 127)) {
            throw WebSearchException.configurationError("Invalid search API key");
        }
        HttpRequest request =
                HttpRequest.newBuilder(endpoint)
                        .timeout(timeout)
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + apiKey)
                        .POST(HttpRequest.BodyPublishers.ofString(json))
                        .build();
        HttpClient transport = client == null ? sharedDefaultHttpClient() : client;
        String scope = endpoint.getHost();
        try {
            return transport.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw WebSearchException.internalError(scope, "Web search was interrupted", null);
        } catch (HttpTimeoutException e) {
            throw WebSearchException.timeout(scope, "Web search timed out");
        } catch (IOException e) {
            throw WebSearchException.upstreamError(scope, true, "Web search transport failed");
        }
    }

    private static String hostScope(String url) {
        try {
            String host = URI.create(url.strip()).getHost();
            return host == null || host.isBlank() ? null : host;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static ToolErrorKind statusKind(int status) {
        if (status == 429) {
            return ToolErrorKind.RATE_LIMITED;
        }
        if (status == 408 || status == 504) {
            return ToolErrorKind.TIMEOUT;
        }
        return ToolErrorKind.UPSTREAM_ERROR;
    }

    private static boolean statusRetriable(int status) {
        return status == 429 || status == 408 || status == 504 || status >= 500;
    }

    private static ToolResultBlock requestError(String message, String url, Exception error) {
        if (error instanceof InterruptedException) {
            Thread.currentThread().interrupt();
            return ToolResultBlock.error(message)
                    .withMetadata(
                            ToolErrorMetadata.of(
                                    ToolErrorKind.INTERNAL_ERROR, hostScope(url), false));
        }
        if (error instanceof HttpTimeoutException) {
            return ToolResultBlock.error(message)
                    .withMetadata(
                            ToolErrorMetadata.of(ToolErrorKind.TIMEOUT, hostScope(url), true));
        }
        if (error instanceof IllegalArgumentException) {
            return ToolResultBlock.error(message)
                    .withMetadata(
                            ToolErrorMetadata.of(
                                    ToolErrorKind.INVALID_ARGUMENT, hostScope(url), false));
        }
        if (error instanceof JsonProcessingException) {
            return ToolResultBlock.error(message)
                    .withMetadata(
                            ToolErrorMetadata.of(
                                    ToolErrorKind.UPSTREAM_ERROR, hostScope(url), false));
        }
        if (error instanceof IOException) {
            return ToolResultBlock.error(message)
                    .withMetadata(
                            ToolErrorMetadata.of(
                                    ToolErrorKind.UPSTREAM_ERROR, hostScope(url), true));
        }
        return ToolResultBlock.error(message)
                .withMetadata(
                        ToolErrorMetadata.of(ToolErrorKind.INTERNAL_ERROR, hostScope(url), false));
    }

    public static final class WebFetchTool {
        /**
         * Percent sign that does not start a two-digit hexadecimal escape. A URL written by a
         * model may hold such literal signs in its path or query (for example {@code
         * https://wttr.in/?format=%l:+%c}), which {@link URI#create(String)} rejects as a
         * malformed escape pair.
         */
        private static final Pattern STRAY_PERCENT = Pattern.compile("%(?![0-9A-Fa-f]{2})");

        /** Separates the scheme of a URL from its authority. */
        private static final String SCHEME_END = "://";

        /** Characters that end the authority of a URL by starting its path, query or fragment. */
        private static final String AUTHORITY_END = "/?#";

        /** Starts the fragment of a URL. */
        private static final char FRAGMENT_START = '#';

        private final HttpClient client;

        public WebFetchTool() {
            this(sharedDefaultHttpClient());
        }

        /** Creates a tool that uses a caller-supplied client (custom proxy, SSL, HTTP version, ...). */
        public WebFetchTool(HttpClient client) {
            this.client = Objects.requireNonNull(client, "client");
        }

        @Tool(
                name = "web_fetch",
                readOnly = true,
                description =
                        "Fetch content from an HTTP(S) URL and return a truncated text preview.")
        public ToolResultBlock webFetch(
                @ToolParam(name = "url", description = "HTTP or HTTPS URL to fetch") String url,
                @ToolParam(
                                name = "max_chars",
                                description = "Max characters to return (default 20000)",
                                required = false)
                        Integer maxChars) {
            if (url == null || url.isBlank()) {
                return ToolResultBlock.error("url is required")
                        .withMetadata(ToolErrorMetadata.of(ToolErrorKind.INVALID_ARGUMENT));
            }
            String trimmed = url.strip();
            if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
                return ToolResultBlock.error("only http/https URLs are allowed")
                        .withMetadata(ToolErrorMetadata.of(ToolErrorKind.INVALID_ARGUMENT));
            }
            int limit = maxChars != null && maxChars > 0 ? Math.min(maxChars, 100_000) : 20_000;
            try {
                HttpRequest request =
                        HttpRequest.newBuilder()
                                .uri(URI.create(encodeStrayPercentSigns(trimmed)))
                                .timeout(Duration.ofSeconds(30))
                                .header("User-Agent", "AgentScope-Harness-WebFetch/1.0")
                                .GET()
                                .build();
                HttpResponse<String> response =
                        client.send(request, HttpResponse.BodyHandlers.ofString());
                String body = response.body() == null ? "" : response.body();
                if (body.length() > limit) {
                    body = body.substring(0, limit) + "\n...[truncated]";
                }
                int status = response.statusCode();
                String payload = "status=" + status + "\n\n" + body;
                if (status < 200 || status >= 300) {
                    return ToolResultBlock.text(payload)
                            .withState(ToolResultState.ERROR)
                            .withMetadata(
                                    ToolErrorMetadata.of(
                                            statusKind(status),
                                            hostScope(trimmed),
                                            statusRetriable(status)));
                }
                return ToolResultBlock.success(payload);
            } catch (Exception e) {
                return requestError("web_fetch failed: " + e.getMessage(), trimmed, e);
            }
        }

        /**
         * Encodes stray percent signs in the path and query as {@code %25}. Valid escapes, the
         * scheme, the authority and the fragment are kept as given.
         */
        private static String encodeStrayPercentSigns(String url) {
            int pathAndQueryStart = url.indexOf(SCHEME_END) + SCHEME_END.length();
            while (pathAndQueryStart < url.length()
                    && AUTHORITY_END.indexOf(url.charAt(pathAndQueryStart)) < 0) {
                pathAndQueryStart++;
            }
            int fragmentStart = url.indexOf(FRAGMENT_START, pathAndQueryStart);
            if (fragmentStart < 0) {
                fragmentStart = url.length();
            }
            String pathAndQuery = url.substring(pathAndQueryStart, fragmentStart);
            return url.substring(0, pathAndQueryStart)
                    + STRAY_PERCENT.matcher(pathAndQuery).replaceAll("%25")
                    + url.substring(fragmentStart);
        }
    }

    public static final class WebSearchTool {
        private final WebSearchProvider provider;

        public WebSearchTool() {
            this(sharedDefaultHttpClient());
        }

        /** Creates a tool that uses a caller-supplied client (custom proxy, SSL, HTTP version, ...). */
        public WebSearchTool(HttpClient client) {
            this(client, System::getenv);
        }

        WebSearchTool(HttpClient client, Function<String, String> envLookup) {
            this(WebSearchProviderResolver.lazy(client, envLookup), true);
        }

        WebSearchTool(
                HttpClient client,
                Function<String, String> envLookup,
                List<WebSearchProviderFactory> factories) {
            this(WebSearchProviderResolver.lazy(client, envLookup, factories), true);
        }

        private WebSearchTool(WebSearchProvider provider, boolean explicit) {
            this.provider = Objects.requireNonNull(provider, "provider");
        }

        public static WebSearchTool withProvider(WebSearchProvider provider) {
            return new WebSearchTool(provider, true);
        }

        @Tool(
                name = "web_search",
                readOnly = true,
                description =
                        "Search the web for information using the configured search provider."
                                + " Returns titles, URLs and snippets.")
        public ToolResultBlock webSearch(
                @ToolParam(name = "query", description = "Search query") String query,
                @ToolParam(
                                name = "max_results",
                                description = "Maximum results (default 5)",
                                required = false)
                        Integer maxResults) {
            if (query == null || query.isBlank()) {
                return ToolResultBlock.error("query is required")
                        .withMetadata(ToolErrorMetadata.of(ToolErrorKind.INVALID_ARGUMENT));
            }
            int limit = maxResults != null && maxResults > 0 ? Math.min(maxResults, 10) : 5;
            try {
                List<WebSearchResult> results = provider.search(query, limit);
                if (results == null || results.isEmpty()) {
                    return ToolResultBlock.success("No results.");
                }
                StringBuilder sb = new StringBuilder();
                int count = 0;
                for (WebSearchResult result : results) {
                    if (result == null) {
                        continue;
                    }
                    if (count == limit) {
                        break;
                    }
                    sb.append(++count)
                            .append(". ")
                            .append(result.title())
                            .append("\n   ")
                            .append(result.url())
                            .append("\n   ")
                            .append(result.snippet())
                            .append("\n\n");
                }
                return ToolResultBlock.success(count == 0 ? "No results." : sb.toString().strip());
            } catch (WebSearchException e) {
                return ToolResultBlock.error(e.getMessage())
                        .withMetadata(
                                ToolErrorMetadata.of(e.getKind(), e.getScope(), e.isRetriable()));
            } catch (Exception e) {
                return requestError("web_search failed", "", e);
            }
        }
    }
}
