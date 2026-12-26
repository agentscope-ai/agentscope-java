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
package io.agentscope.core.tool.mcp;

import static io.agentscope.core.Version.VERSION;

import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientSseClientTransport;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.client.transport.customizer.McpSyncHttpClientRequestCustomizer;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.modern.client.transport.HttpClientMcpTransport;
import io.modelcontextprotocol.modern.client.transport.McpHttpRequestCustomizer;
import io.modelcontextprotocol.modern.client.transport.StdioMcpClientTransport;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.ElicitFormRequest;
import io.modelcontextprotocol.spec.McpSchema.ElicitResult;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCMessage;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import reactor.core.publisher.Mono;

/**
 * Builder for creating MCP client wrappers with fluent configuration.
 *
 * <p>Supports three transport types:
 * <ul>
 * <li>StdIO - for local process communication</li>
 * <li>SSE - for HTTP Server-Sent Events (stateful)</li>
 * <li>StreamableHTTP - for HTTP streaming</li>
 * </ul>
 *
 * <p>Example usage:
 * <pre>{@code
 * // StdIO transport
 * McpClientWrapper client = McpClientBuilder.create("git-mcp")
 *         .stdioTransport("python", "-m", "mcp_server_git")
 *         .buildAsync()
 *         .block();
 *
 * // SSE transport with headers and query parameters
 * McpClientWrapper client = McpClientBuilder.create("remote-mcp")
 *         .sseTransport("https://mcp.example.com/sse")
 *         .header("Authorization", "Bearer " + token)
 *         .queryParam("queryKey", "queryValue")
 *         .timeout(Duration.ofSeconds(60))
 *         .buildAsync()
 *         .block();
 *
 * // HTTP transport with multiple query parameters
 * McpClientWrapper client = McpClientBuilder.create("http-mcp")
 *         .streamableHttpTransport("https://mcp.example.com/http")
 *         .queryParams(Map.of("token", "abc123", "env", "prod"))
 *         .buildSync();
 *
 * // StdIO transport with custom protocol versions
 * McpClientWrapper client = McpClientBuilder.create("mcp")
 *         .stdioTransport("python", "server.py")
 *         .protocolVersions("2024-11-05", "2025-03-26")
 *         .buildAsync()
 *         .block();
 * }</pre>
 */
public class McpClientBuilder {

    private static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(120);
    private static final Duration DEFAULT_INIT_TIMEOUT = Duration.ofSeconds(30);

    private final String name;
    private TransportConfig transportConfig;
    private Duration requestTimeout = DEFAULT_REQUEST_TIMEOUT;
    private Duration initializationTimeout = DEFAULT_INIT_TIMEOUT;
    private Function<ElicitFormRequest, Mono<ElicitResult>> asyncElicitationHandler;
    private Function<ElicitFormRequest, ElicitResult> syncElicitationHandler;
    private List<String> protocolVersions;
    private boolean modernProtocol;
    private boolean legacyHttpRequestCustomizerSet;
    private McpHttpRequestCustomizer modernHttpRequestCustomizer;
    private boolean propagateMeta = true;
    private List<McpToolResultCustomizer> resultCustomizers = List.of();

    private McpClientBuilder(String name) {
        this.name = name;
    }

    /**
     * Creates a new MCP client builder with the specified name.
     *
     * @param name unique identifier for the MCP client
     * @return new builder instance
     */
    public static McpClientBuilder create(String name) {
        if (name == null || name.trim().isEmpty()) {
            throw new IllegalArgumentException("MCP client name cannot be null or empty");
        }
        return new McpClientBuilder(name);
    }

    /**
     * Uses the stateless MCP 2026-07-28 protocol through the SDK's modern client API.
     *
     * <p>The default remains the legacy protocol (2025-11-25 and earlier). Modern protocol supports
     * STDIO and Streamable HTTP; SSE and {@link #protocolVersions(String...)} are legacy-only.
     * Existing registration code is unchanged, but {@code initialize()} on the resulting wrapper
     * only discovers tools and does not send the removed initialization handshake.
     *
     * @return this builder
     * @since 2.1.0
     */
    public McpClientBuilder modernProtocol() {
        this.modernProtocol = true;
        return this;
    }

    /**
     * Configures StdIO transport for local process communication.
     *
     * @param command the executable command
     * @param args    command arguments
     * @return this builder
     */
    public McpClientBuilder stdioTransport(String command, String... args) {
        this.transportConfig = new StdioTransportConfig(command, Arrays.asList(args));
        return this;
    }

    /**
     * Configures StdIO transport with environment variables.
     *
     * @param command the executable command
     * @param args    command arguments list
     * @param env     environment variables
     * @return this builder
     */
    public McpClientBuilder stdioTransport(
            String command, List<String> args, Map<String, String> env) {
        this.transportConfig = new StdioTransportConfig(command, args, env);
        return this;
    }

    /**
     * Configures HTTP SSE (Server-Sent Events) transport for stateful connections.
     *
     * @param url the server URL
     * @return this builder
     */
    public McpClientBuilder sseTransport(String url) {
        this.transportConfig = new SseTransportConfig(url);
        return this;
    }

    /**
     * Customizes the HTTP client for SSE transport (only applicable after calling sseTransport).
     * This allows advanced HTTP client configuration like HTTP/2, custom timeouts, SSL settings, etc.
     *
     * <p>Example usage for HTTP/2:
     * <pre>{@code
     * McpClientWrapper client = McpClientBuilder.create("mcp")
     *         .sseTransport("https://example.com/sse")
     *     .customizeSseClient(clientBuilder ->
     *         clientBuilder.version(java.net.http.HttpClient.Version.HTTP_2))
     *         .buildAsync()
     *         .block();
     * }</pre>
     *
     * @param customizer consumer to customize the HttpClient.Builder
     * @return this builder
     */
    public McpClientBuilder customizeSseClient(Consumer<HttpClient.Builder> customizer) {
        if (transportConfig instanceof SseTransportConfig) {
            ((SseTransportConfig) transportConfig).customizeHttpClient(customizer);
        }
        return this;
    }

    /**
     * Configures HTTP StreamableHTTP transport.
     *
     * @param url the server URL
     * @return this builder
     */
    public McpClientBuilder streamableHttpTransport(String url) {
        this.transportConfig = new StreamableHttpTransportConfig(url);
        return this;
    }

    /**
     * Customizes the HTTP client for StreamableHTTP transport (only applicable
     * after calling streamableHttpTransport).
     * This allows advanced HTTP client configuration like HTTP/2, custom timeouts,
     * SSL settings, etc.
     *
     * <p>
     * Example usage for HTTP/2:
     *
     * <pre>{@code
     * McpClientWrapper client = McpClientBuilder.create("mcp")
     *         .streamableHttpTransport("https://example.com/http")
     *         .customizeStreamableHttpClient(
     *                 clientBuilder -> clientBuilder.version(java.net.http.HttpClient.Version.HTTP_2))
     *         .buildAsync()
     *         .block();
     * }</pre>
     *
     * @param customizer consumer to customize the HttpClient.Builder
     * @return this builder
     */
    public McpClientBuilder customizeStreamableHttpClient(Consumer<HttpClient.Builder> customizer) {
        if (transportConfig instanceof StreamableHttpTransportConfig) {
            ((StreamableHttpTransportConfig) transportConfig).customizeHttpClient(customizer);
        }
        return this;
    }

    /**
     * Registers a per-request HTTP customizer for dynamic request modification
     * (only applicable for HTTP transports: SSE and StreamableHTTP).
     *
     * <p>Unlike {@link #header(String, String)} which sets static headers at build time,
     * this customizer is invoked for <strong>every</strong> HTTP request, enabling
     * dynamic token injection for OAuth/STS scenarios where credentials expire.
     *
     * <p>This method delegates directly to the MCP SDK's
     * {@code httpRequestCustomizer(McpSyncHttpClientRequestCustomizer)} API, which
     * provides the HTTP method, endpoint URI, request body, and transport context
     * for each request.
     *
     * <p>For request-scoped credentials, write a {@link McpTransportContext} under
     * {@link McpTransportContext#KEY} in the calling publisher's Reactor context. Clients built
     * with either {@link #buildSync()} or {@link #buildAsync()} forward it to this customizer.
     * Thread-local values are not automatically propagated across asynchronous boundaries.
     *
     * <p>Example usage with dynamic OAuth token:
     * <pre>{@code
     * McpClientWrapper client = McpClientBuilder.create("mcp-server")
     *         .streamableHttpTransport("https://mcp.example.com/http")
     *         .httpRequestCustomizer((builder, method, uri, body, ctx) -> {
     *             String token = tokenService.getToken();
     *             builder.header("Authorization", "Bearer " + token);
     *         })
     *         .buildSync();
     * }</pre>
     *
     * <p>Example with SSE transport:
     * <pre>{@code
     * McpClientWrapper client = McpClientBuilder.create("mcp-server")
     *         .sseTransport("https://mcp.example.com/sse")
     *         .httpRequestCustomizer((builder, method, uri, body, ctx) -> {
     *             builder.header("Authorization", "Bearer " + tokenProvider.getToken());
     *             builder.header("X-Request-Id", UUID.randomUUID().toString());
     *         })
     *         .buildAsync()
     *         .block();
     * }</pre>
     *
     * @param customizer per-request customizer invoked before each HTTP request
     * @return this builder
     * @since 2.0.0
     */
    public McpClientBuilder httpRequestCustomizer(McpSyncHttpClientRequestCustomizer customizer) {
        this.legacyHttpRequestCustomizerSet = customizer != null;
        if (transportConfig instanceof HttpTransportConfig) {
            ((HttpTransportConfig) transportConfig).setHttpRequestCustomizer(customizer);
        }
        return this;
    }

    /**
     * Registers a per-request customizer for modern Streamable HTTP transport.
     *
     * <p>This customizer uses the modern SDK API and requires {@link #modernProtocol()}. The legacy
     * {@link #httpRequestCustomizer(McpSyncHttpClientRequestCustomizer)} remains available for
     * legacy HTTP transports.
     *
     * @param customizer modern per-request customizer
     * @return this builder
     * @since 2.1.0
     */
    public McpClientBuilder modernHttpRequestCustomizer(McpHttpRequestCustomizer customizer) {
        this.modernHttpRequestCustomizer = customizer;
        return this;
    }

    /**
     * Adds an HTTP header (only applicable for HTTP transports).
     *
     * @param key   header name
     * @param value header value
     * @return this builder
     */
    public McpClientBuilder header(String key, String value) {
        if (transportConfig instanceof HttpTransportConfig) {
            ((HttpTransportConfig) transportConfig).addHeader(key, value);
        }
        return this;
    }

    /**
     * Sets multiple HTTP headers (only applicable for HTTP transports).
     *
     * @param headers map of header name-value pairs
     * @return this builder
     */
    public McpClientBuilder headers(Map<String, String> headers) {
        if (transportConfig instanceof HttpTransportConfig) {
            ((HttpTransportConfig) transportConfig).setHeaders(headers);
        }
        return this;
    }

    /**
     * Adds a query parameter to the URL (only applicable for HTTP transports).
     *
     * <p>
     * Query parameters added via this method will be merged with any existing
     * query parameters in the URL. If the same parameter key exists in both the URL
     * and the added parameters, the added parameter will take precedence.
     *
     * @param key   query parameter name
     * @param value query parameter value
     * @return this builder
     */
    public McpClientBuilder queryParam(String key, String value) {
        if (transportConfig instanceof HttpTransportConfig) {
            ((HttpTransportConfig) transportConfig).addQueryParam(key, value);
        }
        return this;
    }

    /**
     * Sets multiple query parameters (only applicable for HTTP transports).
     *
     * <p>
     * This method replaces any previously added query parameters.
     * Query parameters in the original URL are still preserved and merged.
     *
     * @param queryParams map of query parameter name-value pairs
     * @return this builder
     */
    public McpClientBuilder queryParams(Map<String, String> queryParams) {
        if (transportConfig instanceof HttpTransportConfig) {
            ((HttpTransportConfig) transportConfig).setQueryParams(queryParams);
        }
        return this;
    }

    /**
     * Sets the request timeout duration.
     *
     * @param timeout timeout duration
     * @return this builder
     */
    public McpClientBuilder timeout(Duration timeout) {
        this.requestTimeout = timeout;
        return this;
    }

    /**
     * Sets the initialization timeout duration for the legacy protocol.
     *
     * <p>This setting has no effect with {@link #modernProtocol()} because MCP 2026-07-28 removes
     * the initialization handshake.
     *
     * @param timeout timeout duration
     * @return this builder
     */
    public McpClientBuilder initializationTimeout(Duration timeout) {
        this.initializationTimeout = timeout;
        return this;
    }

    /**
     * Sets the legacy MCP protocol versions that the client supports.
     *
     * <p>This setting is rejected with {@link #modernProtocol()}; the modern client negotiates MCP
     * 2026-07-28 directly.
     *
     * <p>By default, the client only supports "2024-11-05". If the MCP server responds
     * with a different protocol version during initialization (e.g., "2025-03-26"),
     * the connection will fail with "Unsupported protocol version".
     *
     * <p>Use this method to declare support for additional protocol versions:
     * <pre>{@code
     * McpClientWrapper client = McpClientBuilder.create("server")
     *         .stdioTransport("python", "server.py")
     *         .protocolVersions("2024-11-05", "2025-03-26")
     *         .buildAsync()
     *         .block();
     * }</pre>
     *
     * @param versions one or more protocol version strings (e.g., "2024-11-05", "2025-03-26")
     * @return this builder
     * @throws IllegalArgumentException if no versions are provided
     */
    public McpClientBuilder protocolVersions(String... versions) {
        if (versions == null || versions.length == 0) {
            throw new IllegalArgumentException("At least one protocol version must be specified");
        }
        List<String> filtered =
                Arrays.stream(versions).filter(Objects::nonNull).collect(Collectors.toList());
        if (filtered.isEmpty()) {
            throw new IllegalArgumentException(
                    "At least one non-null protocol version must be specified");
        }
        this.protocolVersions = Collections.unmodifiableList(filtered);
        return this;
    }

    /**
     * Registers an asynchronous elicitation handler for processing elicit requests
     * from the server.
     *
     * <p>
     * When an elicitation handler is registered, the client will automatically
     * enable
     * the elicitation capability in ClientCapabilities.
     *
     * <p>
     * This method is for use with {@link #buildAsync()}. The handler returns a
     * {@link Mono}
     * for asynchronous processing.
     *
     * <p>
     * Example usage:
     *
     * <pre>{@code
     * McpClientWrapper client = McpClientBuilder.create("mcp")
     *     .stdioTransport("python", "-m", "mcp_server")
     *     .asyncElicitation(request -> {
     *         // Handle elicitation request asynchronously
     *         return Mono.just(ElicitResult.builder()...build());
     *     })
     *     .buildAsync()
     *     .block();
     * }
     * </pre>
     *
     * @param handler function to handle elicit requests asynchronously
     * @return this builder
     */
    public McpClientBuilder asyncElicitation(
            Function<ElicitFormRequest, Mono<ElicitResult>> handler) {
        this.asyncElicitationHandler = handler;
        return this;
    }

    /**
     * Registers a synchronous elicitation handler for processing elicit requests
     * from the server.
     *
     * <p>
     * When an elicitation handler is registered, the client will automatically
     * enable
     * the elicitation capability in ClientCapabilities.
     *
     * <p>
     * This method is for use with {@link #buildSync()}. The handler returns an
     * {@link ElicitResult}
     * directly for synchronous processing.
     *
     * <p>
     * Example usage:
     *
     * <pre>{@code
     * McpClientWrapper client = McpClientBuilder.create("mcp")
     *     .stdioTransport("python", "-m", "mcp_server")
     *     .syncElicitation(request -> {
     *         // Handle elicitation request synchronously
     *         return ElicitResult.builder()...build();
     *     })
     *     .buildSync();
     * }
     * </pre>
     *
     * @param handler function to handle elicit requests synchronously
     * @return this builder
     */
    public McpClientBuilder syncElicitation(Function<ElicitFormRequest, ElicitResult> handler) {
        this.syncElicitationHandler = handler;
        return this;
    }

    /**
     * Configures whether request metadata is propagated to this MCP server.
     *
     * <p>By default, entries registered under {@link McpMeta} in the runtime context plus the
     * framework tool-call id are sent as the {@code meta} field of every tool call request. For
     * MCP servers that are not fully trusted (e.g. external third-party services), disable the
     * propagation so that internal metadata such as trace ids or callback URLs never leaves the
     * process.
     *
     * <p>Example usage:
     * <pre>{@code
     * McpClientWrapper external = McpClientBuilder.create("external-mcp")
     *         .propagateMeta(false)
     *         .sseTransport("https://mcp.example.com/sse")
     *         .buildAsync()
     *         .block();
     * }</pre>
     *
     * @param propagateMeta true to propagate metadata (default), false to omit the {@code meta}
     *     field entirely from tool call requests
     * @return this builder
     */
    public McpClientBuilder propagateMeta(boolean propagateMeta) {
        this.propagateMeta = propagateMeta;
        return this;
    }

    /**
     * Configures ordered customizers for the MCP tool result metadata exposed to the agent.
     *
     * <p>The server's raw {@code _meta} map is not exposed automatically. When at least one
     * customizer is configured, the map passed to the customizers starts empty and becomes the value
     * stored under {@link McpTool#METADATA_MCP_RESULT_META} on the {@link
     * io.agentscope.core.message.ToolResultBlock}, and from there on {@code ToolResultEndEvent}
     * metadata. Customizers can read the server's raw map from {@link
     * McpToolResultContext#resultMeta()} and copy selected entries or add derived values. They run
     * in list order and the resulting list is fixed when the wrapper is built:
     *
     * <pre>{@code
     * McpClientWrapper customized = McpClientBuilder.create("customized-mcp")
     *         .streamableHttpTransport("https://mcp.example.com/http")
     *         .resultCustomizers(List.of(
     *                 (ctx, resultMetadata) -> {
     *                     Object traceId = ctx.resultMeta().get("traceId");
     *                     if (traceId != null) {
     *                         resultMetadata.put("trace.id", traceId);
     *                     }
     *                 }))
     *         .buildSync();
     * }</pre>
     *
     * <p>The customizer is per connection and applies to every tool on it, including results the
     * server flags as errors. Each customizer failure is logged and skipped without changing the
     * original tool result. See {@link McpToolResultCustomizer} for the contract.
     *
     * @param resultCustomizers ordered customizers to apply; {@code null} means no customizers
     * @return this builder
     */
    public McpClientBuilder resultCustomizers(List<McpToolResultCustomizer> resultCustomizers) {
        this.resultCustomizers =
                resultCustomizers == null ? List.of() : List.copyOf(resultCustomizers);
        return this;
    }

    /**
     * Configures ordered result metadata customizers.
     *
     * @param resultCustomizers ordered customizers to apply
     * @return this builder
     */
    public McpClientBuilder resultCustomizers(McpToolResultCustomizer... resultCustomizers) {
        this.resultCustomizers = resultCustomizers == null ? List.of() : List.of(resultCustomizers);
        return this;
    }

    /**
     * Builds an asynchronous MCP client wrapper.
     *
     * @return Mono emitting the async client wrapper
     */
    public Mono<McpClientWrapper> buildAsync() {
        if (transportConfig == null) {
            return Mono.error(new IllegalStateException("Transport must be configured"));
        }
        if (modernProtocol) {
            return buildModernAsync();
        }

        return Mono.fromCallable(
                () -> {
                    validateLegacyConfiguration();
                    McpClientTransport transport = transportConfig.createTransport();

                    if (protocolVersions != null) {
                        transport =
                                new ProtocolVersionOverrideTransport(transport, protocolVersions);
                    }

                    McpSchema.Implementation clientInfo =
                            McpSchema.Implementation.builder("agentscope-java", VERSION)
                                    .title("AgentScope Java Framework")
                                    .build();

                    McpSchema.ClientCapabilities clientCapabilities =
                            buildCapabilities(asyncElicitationHandler != null);

                    var clientBuilder =
                            McpClient.async(transport)
                                    .requestTimeout(requestTimeout)
                                    .initializationTimeout(initializationTimeout)
                                    .clientInfo(clientInfo)
                                    .capabilities(clientCapabilities);

                    if (asyncElicitationHandler != null) {
                        clientBuilder = clientBuilder.elicitation(asyncElicitationHandler);
                    }

                    McpAsyncClient mcpClient = clientBuilder.build();

                    McpAsyncClientWrapper wrapper =
                            new McpAsyncClientWrapper(name, mcpClient, resultCustomizers);
                    wrapper.setPropagateMeta(propagateMeta);
                    return wrapper;
                });
    }

    /**
     * Builds a synchronous MCP client wrapper (blocking operations).
     *
     * <p>The wrapper forwards {@link McpTransportContext#KEY} from each subscription's Reactor
     * context into the SDK while keeping blocking calls on the boundedElastic scheduler.
     *
     * @return synchronous client wrapper
     */
    public McpClientWrapper buildSync() {
        if (transportConfig == null) {
            throw new IllegalStateException("Transport must be configured");
        }
        if (modernProtocol) {
            return buildModernSync();
        }

        validateLegacyConfiguration();
        McpClientTransport transport = transportConfig.createTransport();

        if (protocolVersions != null) {
            transport = new ProtocolVersionOverrideTransport(transport, protocolVersions);
        }

        McpSchema.Implementation clientInfo =
                McpSchema.Implementation.builder("agentscope-java", VERSION)
                        .title("AgentScope Java Framework")
                        .build();

        McpSchema.ClientCapabilities clientCapabilities =
                buildCapabilities(syncElicitationHandler != null);

        ThreadLocal<McpTransportContext> transportContext = new ThreadLocal<>();
        var clientBuilder =
                McpClient.sync(transport)
                        .transportContextProvider(
                                () -> {
                                    McpTransportContext context = transportContext.get();
                                    return context == null ? McpTransportContext.EMPTY : context;
                                })
                        .requestTimeout(requestTimeout)
                        .initializationTimeout(initializationTimeout)
                        .clientInfo(clientInfo)
                        .capabilities(clientCapabilities);

        if (syncElicitationHandler != null) {
            clientBuilder = clientBuilder.elicitation(syncElicitationHandler);
        }

        McpSyncClient mcpClient = clientBuilder.build();

        McpSyncClientWrapper wrapper =
                new McpSyncClientWrapper(name, mcpClient, resultCustomizers, transportContext);
        wrapper.setPropagateMeta(propagateMeta);
        return wrapper;
    }

    private Mono<McpClientWrapper> buildModernAsync() {
        return Mono.<McpClientWrapper>fromCallable(
                        () -> {
                            validateModernConfiguration();
                            io.modelcontextprotocol.modern.client.transport.McpClientTransport
                                    transport =
                                            transportConfig.createModernTransport(
                                                    modernHttpRequestCustomizer);
                            try {
                                io.modelcontextprotocol.modern.McpSchema.Implementation clientInfo =
                                        io.modelcontextprotocol.modern.McpSchema.Implementation
                                                .builder("agentscope-java", VERSION)
                                                .title("AgentScope Java Framework")
                                                .build();
                                var clientBuilder =
                                        io.modelcontextprotocol.modern.client.McpClient.async(
                                                        transport)
                                                .roundTimeout(requestTimeout)
                                                .callTimeout(requestTimeout)
                                                .clientInfo(clientInfo)
                                                .jsonMapper(
                                                        new JacksonMcpJsonMapper(
                                                                new com.fasterxml.jackson.databind
                                                                        .ObjectMapper()));
                                var elicitationHandler = asyncElicitationHandler;
                                if (elicitationHandler != null) {
                                    clientBuilder =
                                            clientBuilder.formElicitation(
                                                    request ->
                                                            elicitationHandler
                                                                    .apply(
                                                                            ModernMcpSchemaConverter
                                                                                    .toLegacy(
                                                                                            request))
                                                                    .map(
                                                                            ModernMcpSchemaConverter
                                                                                    ::toModern));
                                }
                                ModernMcpAsyncClientWrapper wrapper =
                                        new ModernMcpAsyncClientWrapper(
                                                name,
                                                clientBuilder.build(),
                                                transport,
                                                resultCustomizers);
                                wrapper.setPropagateMeta(propagateMeta);
                                return wrapper;
                            } catch (RuntimeException | Error failure) {
                                closeModernTransportAfterFailure(transport, failure);
                                throw failure;
                            }
                        })
                .doOnDiscard(McpClientWrapper.class, McpClientWrapper::close);
    }

    private McpClientWrapper buildModernSync() {
        validateModernConfiguration();
        io.modelcontextprotocol.modern.client.transport.McpClientTransport transport =
                transportConfig.createModernTransport(modernHttpRequestCustomizer);
        try {
            io.modelcontextprotocol.modern.McpSchema.Implementation clientInfo =
                    io.modelcontextprotocol.modern.McpSchema.Implementation.builder(
                                    "agentscope-java", VERSION)
                            .title("AgentScope Java Framework")
                            .build();
            var clientBuilder =
                    io.modelcontextprotocol.modern.client.McpClient.sync(transport)
                            .roundTimeout(requestTimeout)
                            .callTimeout(requestTimeout)
                            .clientInfo(clientInfo)
                            .jsonMapper(
                                    new JacksonMcpJsonMapper(
                                            new com.fasterxml.jackson.databind.ObjectMapper()));
            var elicitationHandler = syncElicitationHandler;
            if (elicitationHandler != null) {
                clientBuilder =
                        clientBuilder.formElicitation(
                                request ->
                                        ModernMcpSchemaConverter.toModern(
                                                elicitationHandler.apply(
                                                        ModernMcpSchemaConverter.toLegacy(
                                                                request))));
            }
            ModernMcpSyncClientWrapper wrapper =
                    new ModernMcpSyncClientWrapper(
                            name, clientBuilder.build(), transport, resultCustomizers);
            wrapper.setPropagateMeta(propagateMeta);
            return wrapper;
        } catch (RuntimeException | Error failure) {
            closeModernTransportAfterFailure(transport, failure);
            throw failure;
        }
    }

    private static void closeModernTransportAfterFailure(
            io.modelcontextprotocol.modern.client.transport.McpClientTransport transport,
            Throwable constructionFailure) {
        if (transport instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Throwable closeFailure) {
                if (closeFailure != constructionFailure) {
                    constructionFailure.addSuppressed(closeFailure);
                }
            }
        }
    }

    private void validateModernConfiguration() {
        if (transportConfig instanceof SseTransportConfig) {
            throw new IllegalStateException(
                    "Modern MCP protocol does not support SSE; use stdioTransport or"
                            + " streamableHttpTransport");
        }
        if (protocolVersions != null) {
            throw new IllegalStateException(
                    "protocolVersions is legacy-only; the modern client negotiates MCP"
                            + " 2026-07-28 automatically");
        }
        if (legacyHttpRequestCustomizerSet) {
            throw new IllegalStateException(
                    "httpRequestCustomizer is legacy-only; use modernHttpRequestCustomizer with"
                            + " modernProtocol");
        }
        if (modernHttpRequestCustomizer != null
                && !(transportConfig instanceof StreamableHttpTransportConfig)) {
            throw new IllegalStateException(
                    "modernHttpRequestCustomizer requires streamableHttpTransport");
        }
    }

    private void validateLegacyConfiguration() {
        if (modernHttpRequestCustomizer != null) {
            throw new IllegalStateException("modernHttpRequestCustomizer requires modernProtocol");
        }
    }

    /**
     * Builds client capabilities
     * @param withElicitation whether to include elicitation capability
     * @return client capabilities
     */
    private McpSchema.ClientCapabilities buildCapabilities(boolean withElicitation) {
        McpSchema.ClientCapabilities.Builder capabilitiesBuilder =
                McpSchema.ClientCapabilities.builder();
        if (withElicitation) {
            capabilitiesBuilder.elicitation();
        }
        return capabilitiesBuilder.build();
    }

    // ==================== Internal Transport Configuration Classes ====================

    private interface TransportConfig {
        McpClientTransport createTransport();

        default io.modelcontextprotocol.modern.client.transport.McpClientTransport
                createModernTransport(McpHttpRequestCustomizer requestCustomizer) {
            throw new IllegalStateException(
                    "This transport does not support the modern MCP protocol");
        }
    }

    /**
     * A transport decorator that overrides the protocol versions reported to the MCP client.
     *
     * <p>The MCP Java SDK's {@code LifecycleInitializer} performs a strict check:
     * the server's protocol version must be contained in the client's supported versions list.
     * By default, transports only report support for "2024-11-05", causing connections to fail
     * with servers that respond with newer versions (e.g., "2025-03-26").
     *
     * <p>This decorator wraps any {@link McpClientTransport} and overrides
     * {@link #protocolVersions()} to return a user-specified list, while delegating
     * all other operations to the underlying transport.
     */
    private static class ProtocolVersionOverrideTransport implements McpClientTransport {

        private final McpClientTransport delegate;
        private final List<String> versions;

        ProtocolVersionOverrideTransport(McpClientTransport delegate, List<String> versions) {
            this.delegate = delegate;
            this.versions = versions;
        }

        @Override
        public List<String> protocolVersions() {
            return versions;
        }

        @Override
        public Mono<Void> connect(Function<Mono<JSONRPCMessage>, Mono<JSONRPCMessage>> handler) {
            return delegate.connect(handler);
        }

        @Override
        public void setExceptionHandler(Consumer<Throwable> handler) {
            delegate.setExceptionHandler(handler);
        }

        @Override
        public Mono<Void> closeGracefully() {
            return delegate.closeGracefully();
        }

        @Override
        public void close() {
            delegate.close();
        }

        @Override
        public Mono<Void> sendMessage(JSONRPCMessage message) {
            return delegate.sendMessage(message);
        }

        @Override
        public <T> T unmarshalFrom(Object data, TypeRef<T> typeRef) {
            return delegate.unmarshalFrom(data, typeRef);
        }
    }

    private static class StdioTransportConfig implements TransportConfig {
        private final String command;
        private final List<String> args;
        private final Map<String, String> env;

        public StdioTransportConfig(String command, List<String> args) {
            this(command, args, new HashMap<>());
        }

        public StdioTransportConfig(String command, List<String> args, Map<String, String> env) {
            this.command = command;
            this.args = new ArrayList<>(args);
            this.env = new HashMap<>(env);
        }

        @Override
        public McpClientTransport createTransport() {
            return new StdioClientTransport(
                    serverParameters(),
                    new JacksonMcpJsonMapper(new com.fasterxml.jackson.databind.ObjectMapper()));
        }

        @Override
        public io.modelcontextprotocol.modern.client.transport.McpClientTransport
                createModernTransport(McpHttpRequestCustomizer requestCustomizer) {
            return StdioMcpClientTransport.builder(serverParameters())
                    .jsonMapper(
                            new JacksonMcpJsonMapper(
                                    new com.fasterxml.jackson.databind.ObjectMapper()))
                    .start();
        }

        private ServerParameters serverParameters() {
            ServerParameters.Builder paramsBuilder = ServerParameters.builder(command);
            if (!args.isEmpty()) {
                paramsBuilder.args(args);
            }
            if (!env.isEmpty()) {
                paramsBuilder.env(env);
            }
            return paramsBuilder.build();
        }
    }

    private abstract static class HttpTransportConfig implements TransportConfig {
        protected final String url;
        protected Map<String, String> headers = new HashMap<>();
        protected Map<String, String> queryParams = new HashMap<>();
        protected McpSyncHttpClientRequestCustomizer httpRequestCustomizer;

        protected HttpTransportConfig(String url) {
            this.url = url;
        }

        public void addHeader(String key, String value) {
            headers.put(key, value);
        }

        public void setHeaders(Map<String, String> headers) {
            this.headers = new HashMap<>(headers);
        }

        public void addQueryParam(String key, String value) {
            if (key == null) {
                throw new IllegalArgumentException("Query parameter key cannot be null");
            }
            if (value == null) {
                throw new IllegalArgumentException("Query parameter value cannot be null");
            }
            queryParams.put(key, value);
        }

        public void setQueryParams(Map<String, String> queryParams) {
            if (queryParams == null) {
                throw new IllegalArgumentException("Query parameters map cannot be null");
            }
            this.queryParams = new HashMap<>(queryParams);
        }

        public void setHttpRequestCustomizer(McpSyncHttpClientRequestCustomizer customizer) {
            this.httpRequestCustomizer = customizer;
        }

        /**
         * Extracts the endpoint path from URL, merging with additional query
         * parameters.
         * Query parameters from the original URL are merged with additionally
         * configured parameters.
         * Additional parameters take precedence over URL parameters with the same key.
         *
         * @return endpoint path with query parameters (e.g., "/api/sse?token=abc")
         */
        protected String extractEndpoint() {
            URI uri;
            try {
                uri = URI.create(url);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Invalid URL format: " + url, e);
            }

            String endpoint = uri.getPath();
            if (endpoint == null || endpoint.isEmpty()) {
                endpoint = "/";
            }

            // Parse existing query parameters from URL
            Map<String, String> mergedParams = new HashMap<>();
            String existingQuery = uri.getQuery();
            if (existingQuery != null && !existingQuery.isEmpty()) {
                for (String param : existingQuery.split("&")) {
                    // Skip empty parameters
                    if (param.isEmpty()) {
                        continue;
                    }

                    String[] keyValue = param.split("=", 2);
                    String key = keyValue[0];
                    String value = keyValue.length == 2 ? keyValue[1] : "";

                    // URL decode the key and value
                    key = URLDecoder.decode(key, StandardCharsets.UTF_8);
                    value = URLDecoder.decode(value, StandardCharsets.UTF_8);

                    mergedParams.put(key, value);
                }
            }

            // Merge with additional query parameters (additional params take precedence)
            mergedParams.putAll(queryParams);

            // Build query string
            if (!mergedParams.isEmpty()) {
                String queryString =
                        mergedParams.entrySet().stream()
                                .map(
                                        e ->
                                                URLEncoder.encode(
                                                                e.getKey(), StandardCharsets.UTF_8)
                                                        + "="
                                                        + URLEncoder.encode(
                                                                e.getValue(),
                                                                StandardCharsets.UTF_8))
                                .collect(Collectors.joining("&"));
                endpoint += "?" + queryString;
            }

            return endpoint;
        }
    }

    private static class SseTransportConfig extends HttpTransportConfig {
        private HttpClientSseClientTransport.Builder clientTransportBuilder = null;
        private Consumer<HttpClient.Builder> httpClientCustomizer = null;

        public SseTransportConfig(String url) {
            super(url);
        }

        public void clientTransportBuilder(
                HttpClientSseClientTransport.Builder clientTransportBuilder) {
            this.clientTransportBuilder = clientTransportBuilder;
        }

        public void customizeHttpClient(Consumer<HttpClient.Builder> customizer) {
            this.httpClientCustomizer = customizer;
        }

        @Override
        public McpClientTransport createTransport() {
            if (clientTransportBuilder == null) {
                clientTransportBuilder = HttpClientSseClientTransport.builder(url);
            }

            // Apply HTTP client customization if provided
            if (httpClientCustomizer != null) {
                clientTransportBuilder.customizeClient(httpClientCustomizer);
            }

            clientTransportBuilder.sseEndpoint(extractEndpoint());

            McpSyncHttpClientRequestCustomizer effectiveCustomizer =
                    composeRequestCustomizer(headers, httpRequestCustomizer);
            if (effectiveCustomizer != null) {
                clientTransportBuilder.httpRequestCustomizer(effectiveCustomizer);
            }

            return clientTransportBuilder.build();
        }
    }

    private static class StreamableHttpTransportConfig extends HttpTransportConfig {
        private HttpClientStreamableHttpTransport.Builder clientTransportBuilder = null;
        private Consumer<HttpClient.Builder> httpClientCustomizer = null;

        public StreamableHttpTransportConfig(String url) {
            super(url);
        }

        public void clientTransportBuilder(
                HttpClientStreamableHttpTransport.Builder clientTransportBuilder) {
            this.clientTransportBuilder = clientTransportBuilder;
        }

        public void customizeHttpClient(Consumer<HttpClient.Builder> customizer) {
            this.httpClientCustomizer = customizer;
        }

        @Override
        public McpClientTransport createTransport() {
            if (clientTransportBuilder == null) {
                clientTransportBuilder = HttpClientStreamableHttpTransport.builder(url);
            }

            // Apply HTTP client customization if provided
            if (httpClientCustomizer != null) {
                clientTransportBuilder.customizeClient(httpClientCustomizer);
            }

            clientTransportBuilder.endpoint(extractEndpoint());

            McpSyncHttpClientRequestCustomizer effectiveCustomizer =
                    composeRequestCustomizer(headers, httpRequestCustomizer);
            if (effectiveCustomizer != null) {
                clientTransportBuilder.httpRequestCustomizer(effectiveCustomizer);
            }

            return clientTransportBuilder.build();
        }

        @Override
        public io.modelcontextprotocol.modern.client.transport.McpClientTransport
                createModernTransport(McpHttpRequestCustomizer requestCustomizer) {
            HttpClientMcpTransport.Builder builder =
                    HttpClientMcpTransport.builder(modernEndpoint())
                            .jsonMapper(
                                    new JacksonMcpJsonMapper(
                                            new com.fasterxml.jackson.databind.ObjectMapper()));
            if (httpClientCustomizer != null) {
                builder.customizeClient(httpClientCustomizer);
            }
            Map<String, String> staticHeaders = Map.copyOf(headers);
            if (!staticHeaders.isEmpty()) {
                builder.requestCustomizer(
                        McpHttpRequestCustomizer.fromSync(
                                (request, requestHeaders, context) ->
                                        staticHeaders.forEach(requestHeaders::set)));
            }
            if (requestCustomizer != null) {
                builder.requestCustomizer(requestCustomizer);
            }
            return builder.build();
        }

        private URI modernEndpoint() {
            URI endpoint = URI.create(url);
            if (queryParams.isEmpty()) {
                return endpoint;
            }

            List<String> merged = new ArrayList<>();
            String rawQuery = endpoint.getRawQuery();
            if (rawQuery != null && !rawQuery.isEmpty()) {
                // 只解码用于比较的参数名，保留其余参数的原始编码和顺序。
                for (String parameter : rawQuery.split("&", -1)) {
                    int separator = parameter.indexOf('=');
                    String rawKey = separator < 0 ? parameter : parameter.substring(0, separator);
                    if (!queryParams.containsKey(
                            URLDecoder.decode(rawKey, StandardCharsets.UTF_8))) {
                        merged.add(parameter);
                    }
                }
            }
            queryParams.forEach(
                    (key, value) ->
                            merged.add(
                                    URLEncoder.encode(key, StandardCharsets.UTF_8)
                                            + "="
                                            + URLEncoder.encode(value, StandardCharsets.UTF_8)));

            int fragmentStart = url.indexOf('#');
            String fragment = fragmentStart < 0 ? "" : url.substring(fragmentStart);
            String base = fragmentStart < 0 ? url : url.substring(0, fragmentStart);
            if (rawQuery != null) {
                base = base.substring(0, base.indexOf('?'));
            }
            return URI.create(base + "?" + String.join("&", merged) + fragment);
        }
    }

    /**
     * Combines static header configuration with an optional per-request customizer into
     * a single customizer. Returns null when neither is configured.
     */
    private static McpSyncHttpClientRequestCustomizer composeRequestCustomizer(
            Map<String, String> headers, McpSyncHttpClientRequestCustomizer delegate) {
        boolean hasHeaders = headers != null && !headers.isEmpty();
        if (!hasHeaders && delegate == null) {
            return null;
        }
        return (builder, method, uri, body, ctx) -> {
            if (hasHeaders) {
                headers.forEach(builder::header);
            }
            if (delegate != null) {
                delegate.customize(builder, method, uri, body, ctx);
            }
        };
    }
}
