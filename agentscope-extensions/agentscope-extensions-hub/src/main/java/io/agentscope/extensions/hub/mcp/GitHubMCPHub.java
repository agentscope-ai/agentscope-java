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
package io.agentscope.extensions.hub.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import reactor.core.publisher.Mono;

/**
 * Read-only client for the GitHub MCP Registry v0.1 API.
 * Each subscription fetches a single page or detail record. No registry-supplied URL is requested.
 */
public final class GitHubMCPHub implements MCPHub {
    private static final HttpUrl REGISTRY = HttpUrl.get("https://api.mcp.github.com/");
    private static final long MAX_BYTES = 8L * 1024 * 1024;
    private static final ObjectMapper JSON =
            new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final OkHttpClient HTTP =
            new OkHttpClient.Builder()
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .retryOnConnectionFailure(false)
                    .callTimeout(30, TimeUnit.SECONDS)
                    .build();

    private final HttpUrl servers;
    private final String token;

    /** Browse anonymously. */
    public GitHubMCPHub() {
        this(null);
    }

    /** Use an optional bearer token for registry requests only. */
    public GitHubMCPHub(String token) {
        this(REGISTRY, token);
    }

    // Package-private so tests can serve the registry API on loopback.
    GitHubMCPHub(HttpUrl origin, String token) {
        this.servers = origin.newBuilder().addPathSegments("v0.1/servers").build();
        this.token = token == null || token.isBlank() ? null : token;
        if (this.token != null && !this.token.matches("[a-zA-Z0-9._~+/-]+=*")) {
            throw new IllegalArgumentException("Invalid registry bearer token");
        }
    }

    /** Request 1 to 100 entries from the latest version of each server. */
    @Override
    public Mono<Page> listMcps(String q, String cursor, int limit) {
        if (limit < 1 || limit > 100) {
            return Mono.error(new IllegalArgumentException("limit must be between 1 and 100"));
        }
        HttpUrl.Builder url =
                servers.newBuilder()
                        .addQueryParameter("version", "latest")
                        .addQueryParameter("limit", Integer.toString(limit));
        if (cursor != null) {
            url.addQueryParameter("cursor", cursor);
        }
        return get(url.build(), false).map(body -> GitHubMCPMapper.page(body, q));
    }

    /** Fetch the latest version using the full registry name, e.g. {@code org.example/calendar}. */
    @Override
    public Mono<MCPCard> getMcp(String id) {
        if (!GitHubMCPMapper.validName(id)) {
            return Mono.error(new IllegalArgumentException("Expected a registry server name"));
        }
        HttpUrl url =
                servers.newBuilder().addPathSegment(id).addPathSegments("versions/latest").build();
        return get(url, true)
                .mapNotNull(
                        body -> {
                            if (!id.equals(body.path("server").path("name").textValue())) {
                                throw new IllegalArgumentException(
                                        "Unexpected registry server name");
                            }
                            return GitHubMCPMapper.card(body, true);
                        });
    }

    private Mono<JsonNode> get(HttpUrl url, boolean allowMissing) {
        return Mono.create(
                sink -> {
                    Request.Builder request =
                            new Request.Builder().url(url).header("Accept", "application/json");
                    if (token != null) {
                        request.header("Authorization", "Bearer " + token);
                    }
                    Call call = HTTP.newCall(request.build());
                    sink.onCancel(call::cancel);
                    call.enqueue(
                            new Callback() {
                                @Override
                                public void onFailure(Call call, IOException error) {
                                    sink.error(error);
                                }

                                @Override
                                public void onResponse(Call call, Response response) {
                                    try (response) {
                                        if (allowMissing && response.code() == 404) {
                                            sink.success();
                                        } else if (!response.isSuccessful()) {
                                            sink.error(
                                                    new RegistryException(
                                                            response.code(),
                                                            response.header("Retry-After")));
                                        } else {
                                            sink.success(read(response.body()));
                                        }
                                    } catch (IOException | RuntimeException e) {
                                        sink.error(e);
                                    }
                                }
                            });
                });
    }

    private static JsonNode read(ResponseBody body) throws IOException {
        // Bound decoded bytes too, even when Content-Length is missing or compressed.
        if (body.contentLength() > MAX_BYTES || body.source().request(MAX_BYTES + 1)) {
            throw new IOException("Registry response exceeds 8 MiB");
        }
        try {
            JsonNode json = JSON.readTree(body.byteStream());
            if (json != null && json.isObject()) {
                return json;
            }
        } catch (JsonProcessingException ignored) {
            // Do not propagate registry response content in exceptions.
        }
        throw new IOException("Invalid registry JSON response");
    }

    /** Registry HTTP failure. Retry policy is left to the caller. */
    public static final class RegistryException extends IOException {
        private final int statusCode;
        private final String retryAfter;

        private RegistryException(int statusCode, String retryAfter) {
            super("GitHub MCP Registry returned HTTP " + statusCode);
            this.statusCode = statusCode;
            this.retryAfter = retryAfter;
        }

        /** Response status code. */
        public int getStatusCode() {
            return statusCode;
        }

        /** Raw Retry-After header, or null if absent. */
        public String getRetryAfter() {
            return retryAfter;
        }
    }
}
