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
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;

class McpStreamableHttpCompatibilityTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @Test
    void discoversToolsAfterEmptyChunkedTextPlainAcknowledgement() throws Exception {
        Queue<String> methods = new ConcurrentLinkedQueue<>();
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(
                    new Dispatcher() {
                        @Override
                        public MockResponse dispatch(RecordedRequest request) {
                            if (!"POST".equals(request.getMethod())) {
                                return new MockResponse().setResponseCode(405);
                            }
                            if (!"/mcp".equals(request.getPath())) {
                                return new MockResponse().setResponseCode(404);
                            }

                            try {
                                JsonNode message = JSON.readTree(request.getBody().readUtf8());
                                String method = message.path("method").asText();
                                methods.add(method);
                                return switch (method) {
                                    case "initialize" ->
                                            jsonRpcResponse(
                                                    message,
                                                    """
                                                    {
                                                      "protocolVersion": "2025-03-26",
                                                      "capabilities": {"tools": {}},
                                                      "serverInfo": {"name": "test-server", "version": "1.0"}
                                                    }
                                                    """);
                                    case "notifications/initialized" ->
                                            // Reproduce #2959 with no Content-Length header.
                                            new MockResponse()
                                                    .setResponseCode(202)
                                                    .setHeader(
                                                            "Content-Type",
                                                            "text/plain; charset=utf-8")
                                                    .setChunkedBody("", 1);
                                    case "tools/list" ->
                                            jsonRpcResponse(
                                                    message,
                                                    """
                                                    {"tools": [{
                                                      "name": "echo",
                                                      "inputSchema": {"type": "object"}
                                                    }]}
                                                    """);
                                    default -> new MockResponse().setResponseCode(400);
                                };
                            } catch (JsonProcessingException e) {
                                return new MockResponse()
                                        .setResponseCode(400)
                                        .setBody(e.getMessage());
                            }
                        }
                    });

            try (McpClientWrapper client =
                    McpClientBuilder.create("test-client")
                            .streamableHttpTransport(server.url("/mcp").toString())
                            .timeout(TIMEOUT)
                            .initializationTimeout(TIMEOUT)
                            .buildAsync()
                            .block(TIMEOUT)) {
                assertNotNull(client);
                client.initialize().block(TIMEOUT);

                assertNotNull(client.getCachedTool("echo"));
                assertEquals(
                        List.of("initialize", "notifications/initialized", "tools/list"),
                        List.copyOf(methods));
            }
        }
    }

    private static MockResponse jsonRpcResponse(JsonNode request, String result)
            throws JsonProcessingException {
        ObjectNode body = JSON.createObjectNode().put("jsonrpc", "2.0");
        body.set("id", request.get("id"));
        body.set("result", JSON.readTree(result));
        return new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody(body.toString());
    }
}
