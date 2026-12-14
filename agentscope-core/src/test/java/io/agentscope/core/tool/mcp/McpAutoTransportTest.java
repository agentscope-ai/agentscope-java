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

import java.lang.reflect.Field;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class McpAutoTransportTest {
    private static String selectedType(McpClientBuilder builder) throws Exception {
        Field field = McpClientBuilder.class.getDeclaredField("transportConfig");
        field.setAccessible(true);
        return field.get(builder).getClass().getSimpleName();
    }

    @ParameterizedTest
    @CsvSource({
        "https://example.com/sse?token=abc,SseTransportConfig",
        "https://example.com/mcp/messages/?token=abc,SseTransportConfig",
        "https://example.com/mcp?redirect=/sse,StreamableHttpTransportConfig",
        "https://example.com/sse/,StreamableHttpTransportConfig",
        "https://example.com/%73se,StreamableHttpTransportConfig",
        "https://example.com,StreamableHttpTransportConfig"
    })
    void choosesFromUrlPath(String url, String expected) throws Exception {
        assertEquals(
                expected, selectedType(McpClientBuilder.create("test").autoHttpTransport(url)));
    }

    @Test
    void explicitSelectionTakesPrecedenceInEitherOrder() throws Exception {
        assertEquals(
                "StreamableHttpTransportConfig",
                selectedType(
                        McpClientBuilder.create("test")
                                .autoHttpTransport("https://example.com/sse")
                                .streamableHttpTransport("https://example.com/mcp")));
        assertEquals(
                "StreamableHttpTransportConfig",
                selectedType(
                        McpClientBuilder.create("test")
                                .streamableHttpTransport("https://example.com/mcp")
                                .autoHttpTransport("https://example.com/sse")));
        assertEquals(
                "StdioTransportConfig",
                selectedType(
                        McpClientBuilder.create("test")
                                .stdioTransport("server")
                                .autoHttpTransport("https://example.com/sse")));
        assertEquals(
                "StreamableHttpTransportConfig",
                selectedType(
                        McpClientBuilder.create("test")
                                .autoHttpTransport("https://example.com/sse")
                                .autoHttpTransport("https://example.com/mcp")));
    }
}
