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
package io.agentscope.harness.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.agent.EventType;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.StreamOptions;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpClientBuilder;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.agentscope.core.util.JsonUtils;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;

/** Exercises MCP discovery, HarnessAgent and the JSON SSE wire, without a model API key. */
@SuppressWarnings("deprecation")
class McpPermissionSseTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    @TempDir Path work;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void legacyStreamExposesMcpConfirmationBeforeResume(boolean approved) throws Exception {
        try (Fixture fixture = new Fixture(null)) {
            List<JsonNode> pending = fixture.runLegacy(List.of(new UserMessage("Run the tool")));
            assertEquals(0, fixture.toolCalls.get(), "must not call MCP before authorization");
            System.out.println("LEGACY SSE TYPES: " + types(pending));
            assertEquals(
                    1,
                    pending.stream()
                            .filter(e -> e.path("type").asText().equals("REQUIRE_USER_CONFIRM"))
                            .count(),
                    "SSE must expose the authorization request, not just reasoning/termination");
            JsonNode event =
                    pending.stream()
                            .filter(e -> e.path("type").asText().equals("REQUIRE_USER_CONFIRM"))
                            .findFirst()
                            .orElseThrow();
            JsonNode message = event.path("message");
            assertEquals("mcp-test-call", message.path("content").get(0).path("id").asText());
            assertEquals(fixture.toolName, message.path("content").get(0).path("name").asText());
            assertTrue(
                    message.path("metadata")
                            .path(Msg.METADATA_CONFIRM_REQUEST_REPLY_ID)
                            .isTextual());
            assertEquals("asking", message.path("content").get(0).path("state").asText());
            assertEquals(
                    "PERMISSION_ASKING",
                    message.path("metadata").path(Msg.METADATA_GENERATE_REASON).asText());
            assertTrue(
                    types(pending).indexOf("REQUIRE_USER_CONFIRM")
                            < types(pending).indexOf("AGENT_RESULT"));
            assertFalse(types(pending).contains("TOOL_RESULT"));
            ToolUseBlock pendingTool =
                    JsonUtils.getJsonCodec()
                            .fromJson(
                                    message.path("content").get(0).toString(), ToolUseBlock.class);
            List<JsonNode> resumed =
                    fixture.runLegacy(List.of(fixture.confirm(approved, pendingTool)));
            assertEquals(approved ? 1 : 0, fixture.toolCalls.get());
            assertTrue(types(resumed).contains("AGENT_RESULT"));
        }
    }

    @Test
    void typedStreamAlreadyExposesMcpConfirmation() throws Exception {
        try (Fixture fixture = new Fixture(false)) {
            List<JsonNode> pending = fixture.runTyped(List.of(new UserMessage("Run the tool")));
            System.out.println("TYPED SSE TYPES: " + types(pending));
            assertEquals(
                    1,
                    pending.stream()
                            .filter(e -> e.path("type").asText().equals("REQUIRE_USER_CONFIRM"))
                            .count());
            assertEquals(0, fixture.toolCalls.get());
            JsonNode event =
                    pending.stream()
                            .filter(e -> e.path("type").asText().equals("REQUIRE_USER_CONFIRM"))
                            .findFirst()
                            .orElseThrow();
            assertEquals("mcp-test-call", event.path("toolCalls").get(0).path("id").asText());
            assertTrue(event.path("replyId").isTextual());
            ToolUseBlock pendingTool =
                    JsonUtils.getJsonCodec()
                            .fromJson(
                                    event.path("toolCalls").get(0).toString(), ToolUseBlock.class);
            fixture.runTyped(List.of(fixture.confirm(true, pendingTool)));
            assertEquals(1, fixture.toolCalls.get());
        }
    }

    @Test
    void readOnlyMcpToolDoesNotPrompt() throws Exception {
        try (Fixture fixture = new Fixture(true)) {
            List<JsonNode> events = fixture.runLegacy(List.of(new UserMessage("Run the tool")));
            assertFalse(types(events).contains("REQUIRE_USER_CONFIRM"));
            assertEquals(1, fixture.toolCalls.get());
        }
    }

    @Test
    void confirmationCanBeSelectedWithoutAgentResult() throws Exception {
        try (Fixture fixture = new Fixture(false)) {
            List<JsonNode> events =
                    fixture.runLegacy(
                            List.of(new UserMessage("Run the tool")),
                            StreamOptions.builder()
                                    .eventTypes(EventType.REQUIRE_USER_CONFIRM)
                                    .build());
            assertEquals(List.of("REQUIRE_USER_CONFIRM"), types(events));
            assertEquals(0, fixture.toolCalls.get());
        }
    }

    @Test
    void explicitReasoningFilterIsUnchanged() throws Exception {
        try (Fixture fixture = new Fixture(null)) {
            List<JsonNode> events =
                    fixture.runLegacy(
                            List.of(new UserMessage("Run the tool")),
                            StreamOptions.builder().eventTypes(EventType.REASONING).build());
            assertFalse(events.isEmpty());
            assertTrue(types(events).stream().allMatch("REASONING"::equals));
            assertEquals(0, fixture.toolCalls.get());
        }
    }

    private static List<String> types(List<JsonNode> events) {
        return events.stream().map(e -> e.path("type").asText()).toList();
    }

    private final class Fixture implements AutoCloseable {
        private final HttpServer server;
        private final ExecutorService executor = Executors.newCachedThreadPool();
        private final AtomicInteger toolCalls = new AtomicInteger();
        private final AtomicInteger requests = new AtomicInteger();
        private final Boolean readOnlyHint;
        private final McpClientWrapper mcp;
        private final HarnessAgent agent;
        private final String toolName;
        private final RuntimeContext context =
                RuntimeContext.builder().sessionId("permission-sse").build();

        Fixture(Boolean readOnlyHint) throws IOException {
            this.readOnlyHint = readOnlyHint;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(executor);
            server.createContext("/mcp", this::handleMcp);
            server.start();
            mcp =
                    McpClientBuilder.create("local-permission")
                            .streamableHttpTransport(url("/mcp"))
                            .timeout(TIMEOUT)
                            .initializationTimeout(TIMEOUT)
                            .buildAsync()
                            .block(TIMEOUT);
            Toolkit toolkit = new Toolkit();
            toolkit.registerMcpClient(mcp).block(TIMEOUT);
            toolName = toolkit.getToolNames().iterator().next();
            agent =
                    HarnessAgent.builder()
                            .name("mcp-permission-sse")
                            .model(new ScriptedModel())
                            .toolkit(toolkit)
                            .workspace(work)
                            .stateStore(new InMemoryAgentStateStore())
                            .permissionContext(PermissionContextState.builder().build())
                            .build();
        }

        private String url(String path) {
            return "http://127.0.0.1:" + server.getAddress().getPort() + path;
        }

        private ToolUseBlock call() {
            return ToolUseBlock.builder()
                    .id("mcp-test-call")
                    .name(toolName)
                    .input(Map.of("value", "test"))
                    .content("{\"value\":\"test\"}")
                    .build();
        }

        private Msg confirm(boolean approved, ToolUseBlock pendingTool) {
            return Msg.builder()
                    .role(MsgRole.USER)
                    .textContent(approved ? "approved" : "denied")
                    .metadata(
                            Map.of(
                                    Msg.METADATA_CONFIRM_RESULTS,
                                    List.of(new ConfirmResult(approved, pendingTool))))
                    .build();
        }

        List<JsonNode> runLegacy(List<Msg> inputs) throws Exception {
            return runLegacy(inputs, StreamOptions.defaults());
        }

        List<JsonNode> runLegacy(List<Msg> inputs, StreamOptions options) throws Exception {
            return readSse(() -> agent.stream(inputs, options, context));
        }

        List<JsonNode> runTyped(List<Msg> inputs) throws Exception {
            return readSse(() -> agent.streamEvents(inputs, context));
        }

        private List<JsonNode> readSse(Supplier<Flux<?>> source) throws Exception {
            String path = "/events/" + requests.incrementAndGet();
            server.createContext(
                    path,
                    exchange -> {
                        try (exchange) {
                            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                            exchange.sendResponseHeaders(200, 0);
                            for (Object e : source.get().timeout(TIMEOUT).toIterable()) {
                                String json = JsonUtils.getJsonCodec().toJson(e);
                                exchange.getResponseBody()
                                        .write(
                                                ("data: " + json + "\n\n")
                                                        .getBytes(StandardCharsets.UTF_8));
                                exchange.getResponseBody().flush();
                            }
                        }
                    });
            try {
                var response =
                        HttpClient.newHttpClient()
                                .send(
                                        HttpRequest.newBuilder(URI.create(url(path)))
                                                .timeout(TIMEOUT)
                                                .header("Accept", "text/event-stream")
                                                .GET()
                                                .build(),
                                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode());
                List<JsonNode> events = new ArrayList<>();
                for (String line : response.body().split("\n")) {
                    if (line.startsWith("data: ")) events.add(MAPPER.readTree(line.substring(6)));
                }
                return events;
            } finally {
                server.removeContext(path);
            }
        }

        private void handleMcp(HttpExchange exchange) throws IOException {
            try (exchange) {
                if (!"POST".equals(exchange.getRequestMethod())) {
                    exchange.sendResponseHeaders(405, -1);
                    return;
                }
                JsonNode request = MAPPER.readTree(exchange.getRequestBody());
                if (!request.has("id")) {
                    exchange.sendResponseHeaders(202, -1);
                    return;
                }
                String method = request.path("method").asText();
                Object result;
                if ("initialize".equals(method)) {
                    result =
                            Map.of(
                                    "protocolVersion",
                                    request.path("params").path("protocolVersion").asText(),
                                    "capabilities",
                                    Map.of("tools", Map.of()),
                                    "serverInfo",
                                    Map.of("name", "local", "version", "1.0"));
                } else if ("tools/list".equals(method)) {
                    Map<String, Object> tool = new HashMap<>();
                    tool.put("name", "write_value");
                    tool.put("description", "Write a test value");
                    tool.put(
                            "inputSchema",
                            Map.of(
                                    "type",
                                    "object",
                                    "properties",
                                    Map.of("value", Map.of("type", "string"))));
                    if (readOnlyHint != null)
                        tool.put("annotations", Map.of("readOnlyHint", readOnlyHint));
                    result = Map.of("tools", List.of(tool));
                } else if ("tools/call".equals(method)) {
                    toolCalls.incrementAndGet();
                    result =
                            Map.of(
                                    "content",
                                    List.of(Map.of("type", "text", "text", "written")),
                                    "isError",
                                    false);
                } else {
                    throw new IOException("Unexpected MCP method: " + method);
                }
                String json =
                        MAPPER.writeValueAsString(
                                Map.of(
                                        "jsonrpc",
                                        "2.0",
                                        "id",
                                        request.get("id"),
                                        "result",
                                        result));
                if ("initialize".equals(method)) {
                    byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                } else {
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, 0);
                    exchange.getResponseBody()
                            .write(
                                    ("event: message\ndata: " + json + "\n\n")
                                            .getBytes(StandardCharsets.UTF_8));
                }
            }
        }

        @Override
        public void close() {
            agent.close();
            mcp.close();
            server.stop(0);
            executor.shutdownNow();
        }

        private final class ScriptedModel extends ChatModelBase {
            private final AtomicInteger calls = new AtomicInteger();

            @Override
            public String getModelName() {
                return "scripted";
            }

            @Override
            protected Flux<ChatResponse> doStream(
                    List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                return Flux.just(
                        ChatResponse.builder()
                                .content(
                                        calls.getAndIncrement() == 0
                                                ? List.of(call())
                                                : List.of(TextBlock.builder().text("done").build()))
                                .build());
            }
        }
    }
}
