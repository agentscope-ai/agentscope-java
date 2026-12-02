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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.tool.Toolkit;
import io.modelcontextprotocol.modern.client.transport.McpHttpRequestCustomizer;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ModernMcpClientIntegrationTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    private final List<String> requestQueries = new CopyOnWriteArrayList<>();
    private final List<Map<String, List<String>>> requestHeaders = new CopyOnWriteArrayList<>();

    private HttpServer server;
    private String endpoint;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", this::handle);
        server.start();
        endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void syncClientUsesModernProtocolWithoutInitializeHandshake() {
        McpClientWrapper wrapper = modernBuilder().buildSync();
        try {
            Toolkit toolkit = new Toolkit();
            toolkit.registerMcpClient(wrapper).block();
            List<McpSchema.Tool> tools = wrapper.listTools().block();
            McpSchema.CallToolResult result =
                    wrapper.callTool(
                                    "echo",
                                    Map.of("text", "hello"),
                                    Map.of("io.agentscope/test", "metadata"))
                            .block();

            assertToolsAndResult(wrapper, tools, result);
            assertModernRequests();
        } finally {
            wrapper.close();
        }
    }

    @Test
    void asyncClientUsesModernProtocolWithoutInitializeHandshake() {
        McpClientWrapper wrapper = modernBuilder().buildAsync().block();
        assertNotNull(wrapper);
        try {
            wrapper.initialize().block();
            List<McpSchema.Tool> tools = wrapper.listTools().block();
            McpSchema.CallToolResult result =
                    wrapper.callTool(
                                    "echo",
                                    Map.of("text", "hello"),
                                    Map.of("io.agentscope/test", "metadata"))
                            .block();

            assertToolsAndResult(wrapper, tools, result);
            assertModernRequests();
        } finally {
            wrapper.close();
        }
    }

    private McpClientBuilder modernBuilder() {
        return McpClientBuilder.create("modern-test")
                .modernProtocol()
                .streamableHttpTransport(endpoint + "?existing=query")
                .queryParam("tenant", "acme")
                .header("X-Static", "static-value")
                .modernHttpRequestCustomizer(
                        McpHttpRequestCustomizer.fromSync(
                                (request, headers, context) ->
                                        headers.set("X-Dynamic", "dynamic-value")))
                .timeout(Duration.ofSeconds(5));
    }

    private void assertToolsAndResult(
            McpClientWrapper wrapper, List<McpSchema.Tool> tools, McpSchema.CallToolResult result) {
        assertNotNull(tools);
        assertEquals(1, tools.size());
        McpSchema.Tool tool = tools.get(0);
        assertEquals("echo", tool.name());
        assertEquals("Echo tool", tool.title());
        assertEquals("Echo input", tool.description());
        assertEquals(true, tool.annotations().readOnlyHint());
        assertEquals("tool-value", tool.meta().get("toolKey"));
        assertEquals(tool, wrapper.getCachedTool("echo"));

        assertNotNull(result);
        assertFalse(result.isError());
        assertInstanceOf(McpSchema.TextContent.class, result.content().get(0));
        assertEquals("hello world", ((McpSchema.TextContent) result.content().get(0)).text());
        assertEquals(Map.of("ok", true), result.structuredContent());
        assertEquals("trace-1", result.meta().get("traceId"));
    }

    private void assertModernRequests() {
        assertEquals(
                List.of("tools/list", "tools/call"),
                requests.stream().map(request -> request.path("method").asText()).toList());
        assertTrue(
                requests.stream()
                        .noneMatch(
                                request -> "initialize".equals(request.path("method").asText())));
        assertTrue(requestQueries.get(0).contains("existing=query"));
        assertTrue(requestQueries.get(0).contains("tenant=acme"));
        assertEquals("static-value", firstHeader(0, "X-Static"));
        assertEquals("dynamic-value", firstHeader(0, "X-Dynamic"));

        JsonNode call = requests.get(1);
        assertEquals("echo", call.path("params").path("name").asText());
        assertEquals("hello", call.path("params").path("arguments").path("text").asText());
        JsonNode meta = call.path("params").path("_meta");
        assertEquals("2026-07-28", meta.path("io.modelcontextprotocol/protocolVersion").asText());
        assertEquals(
                "agentscope-java",
                meta.path("io.modelcontextprotocol/clientInfo").path("name").asText());
        assertTrue(meta.path("io.modelcontextprotocol/clientCapabilities").isObject());
        assertEquals("metadata", meta.path("io.agentscope/test").asText());
        assertEquals("tools/call", firstHeader(1, "Mcp-Method"));
        assertEquals("echo", firstHeader(1, "Mcp-Name"));
    }

    private String firstHeader(int requestIndex, String name) {
        return requestHeaders.get(requestIndex).entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase(name))
                .flatMap(entry -> entry.getValue().stream())
                .findFirst()
                .orElse(null);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            JsonNode request = objectMapper.readTree(exchange.getRequestBody());
            requests.add(request);
            requestQueries.add(exchange.getRequestURI().getRawQuery());
            requestHeaders.add(exchange.getRequestHeaders());

            ObjectNode response = objectMapper.createObjectNode();
            response.put("jsonrpc", "2.0");
            response.set("id", request.get("id"));
            String method = request.path("method").asText();
            if ("tools/list".equals(method)) {
                writeToolsResult(response);
            } else if ("tools/call".equals(method)) {
                writeCallResult(response);
            } else {
                response.remove("result");
                response.putObject("error").put("code", -32601).put("message", "Unknown method");
            }

            byte[] body = objectMapper.writeValueAsBytes(response);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    private void writeToolsResult(ObjectNode response) {
        ObjectNode result = response.putObject("result");
        result.put("resultType", "complete");
        result.put("ttlMs", 60_000);
        result.put("cacheScope", "private");
        ObjectNode tool = result.putArray("tools").addObject();
        tool.put("name", "echo");
        tool.put("title", "Echo tool");
        tool.put("description", "Echo input");
        ObjectNode inputSchema = tool.putObject("inputSchema");
        inputSchema.put("type", "object");
        inputSchema.putObject("properties").putObject("text").put("type", "string");
        inputSchema.putArray("required").add("text");
        tool.putObject("annotations").put("readOnlyHint", true);
        tool.putObject("_meta").put("toolKey", "tool-value");
    }

    private void writeCallResult(ObjectNode response) {
        ObjectNode result = response.putObject("result");
        result.put("resultType", "complete");
        result.putArray("content").addObject().put("type", "text").put("text", "hello world");
        result.putObject("structuredContent").put("ok", true);
        result.put("isError", false);
        result.putObject("_meta").put("traceId", "trace-1");
    }
}
