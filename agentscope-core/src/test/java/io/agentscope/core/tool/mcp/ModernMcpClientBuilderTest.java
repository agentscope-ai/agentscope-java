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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.modelcontextprotocol.modern.client.transport.McpHttpRequestCustomizer;
import io.modelcontextprotocol.modern.client.transport.StdioMcpClientTransport;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import reactor.core.publisher.BaseSubscriber;

class ModernMcpClientBuilderTest {

    @Test
    void modernProtocolBuildsSyncAndAsyncWrappers() {
        McpToolResultCustomizer customizer = (context, metadata) -> metadata.put("key", "value");
        McpClientWrapper sync =
                McpClientBuilder.create("modern-sync")
                        .modernProtocol()
                        .streamableHttpTransport("https://mcp.example.com/mcp")
                        .propagateMeta(false)
                        .resultCustomizers(customizer)
                        .buildSync();
        McpClientWrapper async =
                McpClientBuilder.create("modern-async")
                        .modernProtocol()
                        .streamableHttpTransport("https://mcp.example.com/mcp")
                        .buildAsync()
                        .block();

        assertInstanceOf(ModernMcpSyncClientWrapper.class, sync);
        assertInstanceOf(ModernMcpAsyncClientWrapper.class, async);
        assertFalse(sync.isPropagateMeta());
        assertEquals(List.of(customizer), sync.getResultCustomizers());
    }

    @Test
    void modernProtocolRejectsSse() {
        McpClientBuilder builder =
                McpClientBuilder.create("modern-sse")
                        .modernProtocol()
                        .sseTransport("https://mcp.example.com/sse");

        IllegalStateException syncError =
                assertThrows(IllegalStateException.class, builder::buildSync);
        assertTrue(syncError.getMessage().contains("does not support SSE"));
        assertThrows(IllegalStateException.class, () -> builder.buildAsync().block());
    }

    @Test
    void modernProtocolRejectsLegacyProtocolVersionOverride() {
        McpClientBuilder builder =
                McpClientBuilder.create("modern-versions")
                        .modernProtocol()
                        .streamableHttpTransport("https://mcp.example.com/mcp")
                        .protocolVersions("2025-11-25");

        assertThrows(IllegalStateException.class, builder::buildSync);
    }

    @Test
    void modernProtocolRejectsLegacyHttpRequestCustomizer() {
        McpClientBuilder builder =
                McpClientBuilder.create("modern-customizer")
                        .modernProtocol()
                        .streamableHttpTransport("https://mcp.example.com/mcp")
                        .httpRequestCustomizer(
                                (request, method, uri, body, context) ->
                                        request.header("X-Test", "value"));

        assertThrows(IllegalStateException.class, builder::buildSync);
    }

    @Test
    void legacyProtocolRejectsModernHttpRequestCustomizer() {
        McpClientBuilder builder =
                McpClientBuilder.create("legacy-customizer")
                        .streamableHttpTransport("https://mcp.example.com/mcp")
                        .modernHttpRequestCustomizer(
                                McpHttpRequestCustomizer.fromSync(
                                        (request, headers, context) ->
                                                headers.set("X-Test", "value")));

        assertThrows(IllegalStateException.class, builder::buildSync);
    }

    @Test
    void modernProtocolRejectsLegacyCustomizerConfiguredBeforeTransport() {
        McpClientBuilder builder =
                McpClientBuilder.create("modern-customizer")
                        .httpRequestCustomizer((request, method, uri, body, context) -> {})
                        .streamableHttpTransport("https://mcp.example.com/mcp")
                        .modernProtocol();

        assertThrows(IllegalStateException.class, builder::buildSync);
        assertThrows(IllegalStateException.class, () -> builder.buildAsync().block());
    }

    @Test
    void modernHttpCustomizerRequiresStreamableHttpTransport() {
        McpClientBuilder builder =
                McpClientBuilder.create("modern-stdio")
                        .modernProtocol()
                        .stdioTransport("unused")
                        .modernHttpRequestCustomizer(
                                McpHttpRequestCustomizer.fromSync(
                                        (request, headers, context) -> {}));

        IllegalStateException error = assertThrows(IllegalStateException.class, builder::buildSync);
        assertTrue(error.getMessage().contains("requires streamableHttpTransport"));
        assertThrows(IllegalStateException.class, () -> builder.buildAsync().block());
    }

    @Test
    void syncConstructionFailureClosesStartedStdioTransport() {
        StdioMcpClientTransport.Builder transportBuilder =
                mock(StdioMcpClientTransport.Builder.class);
        StdioMcpClientTransport transport = mock(StdioMcpClientTransport.class);
        when(transportBuilder.jsonMapper(any())).thenReturn(transportBuilder);
        when(transportBuilder.start()).thenReturn(transport);
        try (MockedStatic<StdioMcpClientTransport> transports =
                mockStatic(StdioMcpClientTransport.class)) {
            transports
                    .when(() -> StdioMcpClientTransport.builder(any()))
                    .thenReturn(transportBuilder);
            McpClientBuilder builder = invalidTimeoutStdioBuilder();

            assertThrows(IllegalArgumentException.class, builder::buildSync);

            verify(transport).close();
        }
    }

    @Test
    void asyncConstructionFailureClosesStartedStdioTransport() {
        StdioMcpClientTransport.Builder transportBuilder =
                mock(StdioMcpClientTransport.Builder.class);
        StdioMcpClientTransport transport = mock(StdioMcpClientTransport.class);
        when(transportBuilder.jsonMapper(any())).thenReturn(transportBuilder);
        when(transportBuilder.start()).thenReturn(transport);
        try (MockedStatic<StdioMcpClientTransport> transports =
                mockStatic(StdioMcpClientTransport.class)) {
            transports
                    .when(() -> StdioMcpClientTransport.builder(any()))
                    .thenReturn(transportBuilder);
            McpClientBuilder builder = invalidTimeoutStdioBuilder();

            assertThrows(IllegalArgumentException.class, () -> builder.buildAsync().block());

            verify(transport).close();
        }
    }

    @Test
    void asyncCancellationClosesStartedStdioTransport() {
        StdioMcpClientTransport.Builder transportBuilder =
                mock(StdioMcpClientTransport.Builder.class);
        StdioMcpClientTransport transport = mock(StdioMcpClientTransport.class);
        BaseSubscriber<McpClientWrapper> subscriber = new BaseSubscriber<>() {};
        when(transportBuilder.jsonMapper(any())).thenReturn(transportBuilder);
        when(transportBuilder.start())
                .thenAnswer(
                        ignored -> {
                            subscriber.cancel();
                            return transport;
                        });
        try (MockedStatic<StdioMcpClientTransport> transports =
                mockStatic(StdioMcpClientTransport.class)) {
            transports
                    .when(() -> StdioMcpClientTransport.builder(any()))
                    .thenReturn(transportBuilder);

            McpClientBuilder.create("cancel")
                    .modernProtocol()
                    .stdioTransport("unused")
                    .buildAsync()
                    .subscribe(subscriber);

            verify(transport).close();
        }
    }

    private static McpClientBuilder invalidTimeoutStdioBuilder() {
        return McpClientBuilder.create("invalid-timeout")
                .modernProtocol()
                .stdioTransport("unused")
                .timeout(Duration.ZERO);
    }
}
