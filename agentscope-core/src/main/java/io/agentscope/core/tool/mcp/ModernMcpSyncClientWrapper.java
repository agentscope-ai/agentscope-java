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
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

final class ModernMcpSyncClientWrapper extends ModernMcpClientWrapper {

    private final McpSyncClient client;

    ModernMcpSyncClientWrapper(
            String name,
            McpSyncClient client,
            McpClientTransport transport,
            List<McpToolResultCustomizer> resultCustomizers) {
        super(name, transport, resultCustomizers);
        this.client = client;
    }

    @Override
    Mono<List<McpSchema.Tool>> fetchTools() {
        return Mono.fromCallable(() -> client.listTools().list().tools())
                .map(ModernMcpSchemaConverter::toLegacyTools)
                .subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    Mono<McpSchema.CallToolResult> invokeTool(
            String toolName, Map<String, Object> arguments, Map<String, Object> meta) {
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
                .subscribeOn(Schedulers.boundedElastic());
    }
}
