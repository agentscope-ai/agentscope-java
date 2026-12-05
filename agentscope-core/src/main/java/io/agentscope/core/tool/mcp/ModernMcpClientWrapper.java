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

import io.modelcontextprotocol.modern.client.transport.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

abstract class ModernMcpClientWrapper extends McpClientWrapper {

    private static final Logger logger = LoggerFactory.getLogger(ModernMcpClientWrapper.class);

    private final McpClientTransport transport;
    private final Object lifecycleLock = new Object();
    private boolean closed;

    ModernMcpClientWrapper(
            String name, McpClientTransport transport, List<McpToolResultCustomizer> customizers) {
        super(name, customizers);
        this.transport = transport;
    }

    @Override
    public final Mono<Void> initialize() {
        return Mono.defer(
                () -> {
                    synchronized (lifecycleLock) {
                        requireOpen();
                        if (initialized) {
                            return Mono.empty();
                        }
                    }
                    return fetchTools()
                            .doOnNext(this::cacheInitialTools)
                            .doOnError(
                                    error ->
                                            logger.error(
                                                    "Failed to discover tools from modern MCP"
                                                            + " client: {}",
                                                    name,
                                                    error))
                            .then();
                });
    }

    private void cacheInitialTools(List<McpSchema.Tool> tools) {
        synchronized (lifecycleLock) {
            requireOpen();
            tools.forEach(tool -> cachedTools.put(tool.name(), tool));
            initialized = true;
        }
    }

    @Override
    public final Mono<List<McpSchema.Tool>> listTools() {
        return Mono.defer(
                () -> {
                    requireInitialized();
                    return fetchTools();
                });
    }

    abstract Mono<List<McpSchema.Tool>> fetchTools();

    @Override
    public final Mono<McpSchema.CallToolResult> callTool(
            String toolName, Map<String, Object> arguments) {
        return callTool(toolName, arguments, null);
    }

    @Override
    public final Mono<McpSchema.CallToolResult> callTool(
            String toolName, Map<String, Object> arguments, Map<String, Object> meta) {
        return Mono.defer(
                        () -> {
                            requireInitialized();
                            return invokeTool(toolName, arguments, meta);
                        })
                .doOnNext(
                        result -> {
                            if (Boolean.TRUE.equals(result.isError())) {
                                logger.warn(
                                        "Modern MCP tool '{}' returned error: {}",
                                        toolName,
                                        result.content());
                            }
                        })
                .doOnError(
                        error ->
                                logger.error(
                                        "Failed to call modern MCP tool '{}': {}",
                                        toolName,
                                        error.getMessage()));
    }

    abstract Mono<McpSchema.CallToolResult> invokeTool(
            String toolName, Map<String, Object> arguments, Map<String, Object> meta);

    private void requireInitialized() {
        synchronized (lifecycleLock) {
            requireOpen();
            if (!initialized) {
                throw new IllegalStateException("MCP client '" + name + "' not initialized");
            }
        }
    }

    private void requireOpen() {
        if (closed) {
            throw new IllegalStateException("MCP client '" + name + "' is closed");
        }
    }

    @Override
    public final void close() {
        synchronized (lifecycleLock) {
            if (closed) {
                return;
            }
            closed = true;
            initialized = false;
            cachedTools.clear();
        }
        if (transport instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception error) {
                logger.warn("Failed to close modern MCP transport: {}", name, error);
            }
        }
    }
}
