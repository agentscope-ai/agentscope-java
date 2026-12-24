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

import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.spec.McpClientSession;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.time.Duration;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/** Direct tool operations for Streamable HTTP servers that accept requests without initialization. */
final class StatelessMcpClientWrapper extends McpClientWrapper {
    private static final Logger logger = LoggerFactory.getLogger(StatelessMcpClientWrapper.class);
    private static final Duration MAX_CLEANUP_TIMEOUT = Duration.ofSeconds(2);
    private static final TypeRef<McpSchema.ListToolsResult> LIST_RESULT = new TypeRef<>() {};
    private static final TypeRef<McpSchema.CallToolResult> CALL_RESULT = new TypeRef<>() {};

    // Guarded by this. A closed wrapper must not retain the shared JDK client on Java 17.
    private Function<McpTransportContext, McpClientTransport> transports;
    private final Duration timeout;
    private final boolean hasHttpCustomizer;
    private final Sinks.Empty<Void> shutdown = Sinks.empty();
    // Transport contexts are opaque. Only subscribers using the same instance can share discovery.
    private final Map<McpTransportContext, Discovery> discoveries = new IdentityHashMap<>();
    private boolean closed;

    StatelessMcpClientWrapper(
            String name,
            Function<McpTransportContext, McpClientTransport> transports,
            Duration timeout,
            List<McpToolResultCustomizer> customizers,
            boolean hasHttpCustomizer) {
        super(name, customizers);
        this.transports = transports;
        this.timeout = timeout;
        this.hasHttpCustomizer = hasHttpCustomizer;
    }

    @Override
    public boolean isStateless() {
        return true;
    }

    @Override
    public Mono<Void> initialize() {
        return Mono.defer(
                () -> {
                    synchronized (this) {
                        if (closed) {
                            return Mono.error(closedError());
                        }
                        // McpClientManager discovers tools separately.
                        initialized = true;
                        return Mono.empty();
                    }
                });
    }

    @Override
    public Mono<List<McpSchema.Tool>> listTools() {
        return Mono.deferContextual(
                ctx -> {
                    McpTransportContext key =
                            ctx.getOrDefault(McpTransportContext.KEY, McpTransportContext.EMPTY);
                    // A customizer can supply different credentials even when the context is empty.
                    if (hasHttpCustomizer && key == McpTransportContext.EMPTY) {
                        return discover();
                    }
                    synchronized (this) {
                        if (closed) {
                            return Mono.error(closedError());
                        }
                        // Count the waiter before downstream onSubscribe can cancel another one.
                        return discoveries.computeIfAbsent(key, Discovery::new).join();
                    }
                });
    }

    private Mono<List<McpSchema.Tool>> discover() {
        // A per-request timeout alone cannot bound a sequence of fast, non-ending pages.
        return execute(session -> fetchTools(session).timeout(timeout));
    }

    private final class Discovery {
        private final McpTransportContext key;
        private final Sinks.Empty<List<McpSchema.Tool>> cancelled = Sinks.empty();
        private final Mono<List<McpSchema.Tool>> result;
        private int waiters;

        Discovery(McpTransportContext key) {
            this.key = key;
            // Subscribe to cancellation first: the only waiter may cancel in onSubscribe.
            // Remove before caching the terminal signal so a retry sees a fresh discovery.
            result =
                    Mono.firstWithSignal(
                                    cancelled.asMono(),
                                    discover()
                                            .contextWrite(
                                                    ctx -> ctx.put(McpTransportContext.KEY, key)))
                            .doOnTerminate(this::remove)
                            .cache();
        }

        // Called under the wrapper lock. No HTTP subscription or disposal runs under it.
        Mono<List<McpSchema.Tool>> join() {
            waiters++;
            return result.doFinally(ignored -> leave());
        }

        private void remove() {
            synchronized (StatelessMcpClientWrapper.this) {
                discoveries.remove(key, this);
            }
        }

        private void leave() {
            synchronized (StatelessMcpClientWrapper.this) {
                if (--waiters != 0 || !discoveries.remove(key, this)) {
                    return;
                }
            }
            cancelled.tryEmitEmpty();
        }
    }

    private static Mono<List<McpSchema.Tool>> fetchTools(McpClientSession session) {
        Set<String> visited = new HashSet<>();
        return listPage(session, McpSchema.FIRST_PAGE)
                .expand(
                        page -> {
                            String cursor = page.nextCursor();
                            if (cursor == null || cursor.isEmpty()) {
                                return Mono.empty();
                            }
                            if (!visited.add(cursor)) {
                                return Mono.error(
                                        new IllegalStateException(
                                                "Repeated MCP tools/list cursor"));
                            }
                            return listPage(session, cursor);
                        })
                .concatMapIterable(McpSchema.ListToolsResult::tools)
                .collectList()
                .map(List::copyOf);
    }

    private static Mono<McpSchema.ListToolsResult> listPage(
            McpClientSession session, String cursor) {
        return session.sendRequest(
                McpSchema.METHOD_TOOLS_LIST,
                new McpSchema.PaginatedRequest(cursor, null),
                LIST_RESULT);
    }

    @Override
    public Mono<McpSchema.CallToolResult> callTool(String toolName, Map<String, Object> arguments) {
        return callTool(toolName, arguments, null);
    }

    @Override
    public Mono<McpSchema.CallToolResult> callTool(
            String toolName, Map<String, Object> arguments, Map<String, Object> meta) {
        return execute(
                session ->
                        session.sendRequest(
                                McpSchema.METHOD_TOOLS_CALL,
                                new McpSchema.CallToolRequest(toolName, arguments, meta),
                                CALL_RESULT));
    }

    private <T> Mono<T> execute(Function<McpClientSession, Mono<T>> operation) {
        return Mono.deferContextual(
                ctx -> {
                    Function<McpTransportContext, McpClientTransport> factory;
                    synchronized (this) {
                        if (closed) {
                            return Mono.error(closedError());
                        }
                        factory = transports;
                    }
                    McpTransportContext context =
                            ctx.getOrDefault(McpTransportContext.KEY, McpTransportContext.EMPTY);
                    // Closing a session dismisses pending requests. The transport separately owns
                    // the HTTP exchange and any server event stream.
                    Mono<T> request =
                            Mono.usingWhen(
                                    Mono.fromSupplier(() -> factory.apply(context)),
                                    transport -> withSession(transport, operation),
                                    this::closeTransport);
                    // Whichever finishes first cancels the other, including during shutdown.
                    return Mono.firstWithSignal(
                            shutdown.asMono().then(Mono.error(this::closedError)), request);
                });
    }

    static Duration cleanupTimeout(Duration timeout) {
        return timeout.compareTo(MAX_CLEANUP_TIMEOUT) < 0 ? timeout : MAX_CLEANUP_TIMEOUT;
    }

    private Mono<Void> closeTransport(McpClientTransport transport) {
        // usingWhen would otherwise replace a successful tool result or the original error.
        Mono<Void> close = Mono.defer(transport::closeGracefully);
        if (transport instanceof HttpClientStreamableHttpTransport) {
            // SDK 2.2 disposes open streams on completion/error, not on cancellation.
            // Only shield our bounded HTTP close. The DELETE itself has its own deadline.
            close = close.cache();
        }
        return close.timeout(cleanupTimeout(timeout))
                .onErrorResume(
                        error -> {
                            logger.warn(
                                    "Failed to close stateless MCP transport for '{}': {}",
                                    name,
                                    error.getClass().getSimpleName());
                            return Mono.empty();
                        });
    }

    private <T> Mono<T> withSession(
            McpClientTransport transport, Function<McpClientSession, Mono<T>> operation) {
        return Mono.using(
                () -> new McpClientSession(timeout, transport, Map.of(), Map.of(), hook -> hook),
                operation,
                McpClientSession::close);
    }

    private IllegalStateException closedError() {
        return new IllegalStateException("MCP client '" + name + "' is closed");
    }

    @Override
    public void close() {
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            transports = null;
            initialized = false;
            discoveries.clear();
        }
        shutdown.tryEmitEmpty();
    }
}
