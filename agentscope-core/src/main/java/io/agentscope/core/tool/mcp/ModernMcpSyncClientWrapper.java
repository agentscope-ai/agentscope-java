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

import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.transport.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

final class ModernMcpSyncClientWrapper extends McpClientWrapper {

    private static final Logger logger = LoggerFactory.getLogger(ModernMcpSyncClientWrapper.class);

    private final McpSyncClient client;
    private final McpClientTransport transport;
    private final AtomicBoolean closed = new AtomicBoolean();

    ModernMcpSyncClientWrapper(
            String name,
            McpSyncClient client,
            McpClientTransport transport,
            List<McpToolResultCustomizer> resultCustomizers) {
        super(name, resultCustomizers);
        this.client = client;
        this.transport = transport;
    }

    @Override
    public Mono<Void> initialize() {
        if (initialized) {
            return Mono.empty();
        }
        return fetchTools()
                .doOnNext(
                        tools -> {
                            tools.forEach(tool -> cachedTools.put(tool.name(), tool));
                            initialized = true;
                        })
                .doOnError(
                        e ->
                                logger.error(
                                        "Failed to discover tools from modern MCP client: {}",
                                        name,
                                        e))
                .then();
    }

    @Override
    public Mono<List<McpSchema.Tool>> listTools() {
        if (!initialized) {
            return Mono.error(
                    new IllegalStateException("MCP client '" + name + "' not initialized"));
        }
        return fetchTools();
    }

    private Mono<List<McpSchema.Tool>> fetchTools() {
        return Mono.fromCallable(() -> client.listTools().list().tools())
                .map(ModernMcpSchemaConverter::toLegacyTools)
                .subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public Mono<McpSchema.CallToolResult> callTool(String toolName, Map<String, Object> arguments) {
        return callTool(toolName, arguments, null);
    }

    @Override
    public Mono<McpSchema.CallToolResult> callTool(
            String toolName, Map<String, Object> arguments, Map<String, Object> meta) {
        if (!initialized) {
            return Mono.error(
                    new IllegalStateException("MCP client '" + name + "' not initialized"));
        }

        return Mono.fromCallable(
                        () -> {
                            McpSyncClient.ToolSpec spec = client.tool(toolName);
                            if (arguments != null) {
                                spec = spec.arguments(arguments);
                            }
                            if (meta != null) {
                                spec = spec.meta(meta);
                            }
                            return ModernMcpSchemaConverter.toLegacy(spec.call());
                        })
                .subscribeOn(Schedulers.boundedElastic())
                .doOnSuccess(
                        result -> {
                            if (Boolean.TRUE.equals(result.isError())) {
                                logger.warn(
                                        "Modern MCP tool '{}' returned error: {}",
                                        toolName,
                                        result.content());
                            }
                        })
                .doOnError(
                        e ->
                                logger.error(
                                        "Failed to call modern MCP tool '{}': {}",
                                        toolName,
                                        e.getMessage()));
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true) && transport instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception e) {
                logger.warn("Failed to close modern MCP transport: {}", name, e);
            }
        }
        initialized = false;
        cachedTools.clear();
    }
}
