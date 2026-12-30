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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.tool.Toolkit;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.client.transport.customizer.McpSyncHttpClientRequestCustomizer;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

class McpTransportContextPropagationTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void reusingBuilderIsolatesStaticHeadersAcrossClients(boolean async, boolean sse)
            throws Exception {
        try (TestServer server = new TestServer(1, sse)) {
            McpClientBuilder builder = server.clientBuilder();
            try (McpClientWrapper first =
                            buildClient(builder.header("Authorization", "Bearer first"), async);
                    McpClientWrapper second =
                            buildClient(builder.header("Authorization", "Bearer second"), async);
                    McpClientWrapper cleared = buildClient(builder.headers(Map.of()), async)) {
                assertEquals(
                        List.of("Bearer first", "Bearer second", "<missing>"),
                        List.of(
                                echoAuthorization(first),
                                echoAuthorization(second),
                                echoAuthorization(cleared)));
            }
        }
    }

    private static McpClientWrapper buildClient(McpClientBuilder builder, boolean async) {
        return async ? builder.buildAsync().block(TIMEOUT) : builder.buildSync();
    }

    private static String echoAuthorization(McpClientWrapper client) {
        client.initialize().block(TIMEOUT);
        return text(client.callTool("echo", Map.of()).block(TIMEOUT));
    }

    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void forwardsContextForInitializationDiscoveryAndEachSubscription(boolean async, boolean sse)
            throws Exception {
        try (TestServer server = new TestServer(1, sse);
                McpClientWrapper client = server.client(async)) {
            withToken(client.initialize(), "bootstrap").block(TIMEOUT);
            assertTrue(server.getReceived.await(5, TimeUnit.SECONDS));
            assertEquals(4, server.requests.size());
            assertTrue(
                    server.requests.stream()
                            .allMatch(
                                    request -> request.authorization().equals("Bearer bootstrap")));

            withToken(client.listTools(), "discovery").block(TIMEOUT);
            assertEquals("Bearer discovery", server.requests.get(4).authorization());

            Mono<McpSchema.CallToolResult> call = client.callTool("echo", Map.of());
            assertEquals("Bearer alice", text(withToken(call, "alice").block(TIMEOUT)));
            assertEquals("Bearer bob", text(withToken(call, "bob").block(TIMEOUT)));
            assertEquals("<missing>", text(call.block(TIMEOUT)));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void propagatesThroughOneAgentsConcurrentCallAndStreamEvents(boolean async) throws Exception {
        try (TestServer server = new TestServer(2);
                McpClientWrapper client = server.client(async)) {
            Toolkit toolkit = new Toolkit();
            withToken(toolkit.registerMcpClient(client), "bootstrap").block(TIMEOUT);
            String toolName = toolkit.getToolNames().iterator().next();
            ReActAgent agent =
                    ReActAgent.builder()
                            .name("shared-agent")
                            .model(new EchoModel(toolName))
                            .toolkit(toolkit)
                            .build();

            Mono<Msg> alice =
                    withToken(
                                    agent.call(
                                            "echo",
                                            RuntimeContext.builder()
                                                    .sessionId("alice-session")
                                                    .userId("alice")
                                                    .build()),
                                    "alice")
                            .subscribeOn(Schedulers.boundedElastic());
            Mono<Msg> bob =
                    agent.streamEvents(
                                    "echo",
                                    RuntimeContext.builder()
                                            .sessionId("bob-session")
                                            .userId("bob")
                                            .build())
                            .contextWrite(ctx -> ctx.put(McpTransportContext.KEY, token("bob")))
                            .ofType(AgentResultEvent.class)
                            .map(AgentResultEvent::getResult)
                            .single()
                            .subscribeOn(Schedulers.boundedElastic());

            var results = Mono.zip(alice, bob).block(TIMEOUT);
            assertEquals("Bearer alice", results.getT1().getTextContent());
            assertEquals("Bearer bob", results.getT2().getTextContent());
        }
    }

    @Test
    void wrappingAnExternalSyncClientPreservesItsContextProvider() throws Exception {
        try (TestServer server = new TestServer(1)) {
            var transport =
                    HttpClientStreamableHttpTransport.builder(server.url())
                            .endpoint("/mcp")
                            .httpRequestCustomizer(server.customizer())
                            .build();
            var sdkClient =
                    McpClient.sync(transport)
                            .requestTimeout(TIMEOUT)
                            .initializationTimeout(TIMEOUT)
                            .transportContextProvider(() -> token("external"))
                            .build();
            try (McpClientWrapper client = new McpSyncClientWrapper("external", sdkClient)) {
                withToken(client.initialize(), "caller").block(TIMEOUT);
                assertEquals(
                        "Bearer external",
                        text(
                                withToken(client.callTool("echo", Map.of()), "caller")
                                        .block(TIMEOUT)));
            }
        }
    }

    private static McpTransportContext token(String value) {
        return McpTransportContext.create(Map.of("token", value));
    }

    private static <T> Mono<T> withToken(Mono<T> publisher, String value) {
        return publisher.contextWrite(ctx -> ctx.put(McpTransportContext.KEY, token(value)));
    }

    private static String text(McpSchema.CallToolResult result) {
        return ((McpSchema.TextContent) result.content().get(0)).text();
    }

    private record Request(String method, String authorization) {}

    private static final class EchoModel implements Model {
        private final String toolName;

        EchoModel(String toolName) {
            this.toolName = toolName;
        }

        @Override
        public String getModelName() {
            return "local-echo";
        }

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            return Flux.defer(
                    () -> {
                        var result =
                                messages.stream()
                                        .flatMap(message -> message.getContent().stream())
                                        .filter(ToolResultBlock.class::isInstance)
                                        .map(ToolResultBlock.class::cast)
                                        .findFirst();
                        List<ContentBlock> content =
                                result.isPresent()
                                        ? result.get().getOutput()
                                        : List.of(
                                                ToolUseBlock.builder()
                                                        .id(UUID.randomUUID().toString())
                                                        .name(toolName)
                                                        .input(Map.of())
                                                        .build());
                        return Flux.just(ChatResponse.builder().content(content).build());
                    });
        }
    }

    private static final class TestServer implements AutoCloseable {
        private final ObjectMapper mapper = new ObjectMapper();
        private final List<Request> requests = new CopyOnWriteArrayList<>();
        private final CountDownLatch getReceived = new CountDownLatch(1);
        private final CountDownLatch concurrentCalls;
        private final CountDownLatch closed = new CountDownLatch(1);
        private final ExecutorService executor = Executors.newCachedThreadPool();
        private final HttpServer server;
        private final boolean sse;
        private volatile OutputStream eventStream;

        TestServer(int concurrentCalls) throws IOException {
            this(concurrentCalls, false);
        }

        TestServer(int concurrentCalls, boolean sse) throws IOException {
            this.concurrentCalls = new CountDownLatch(concurrentCalls);
            this.sse = sse;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(executor);
            server.createContext("/", this::handle);
            server.start();
        }

        private String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + (sse ? "/sse" : "/mcp");
        }

        private McpSyncHttpClientRequestCustomizer customizer() {
            return (builder, method, uri, body, context) -> {
                String value = (String) context.get("token");
                if (value != null) {
                    builder.header("Authorization", "Bearer " + value);
                }
            };
        }

        private McpClientBuilder clientBuilder() {
            McpClientBuilder builder = McpClientBuilder.create("echo");
            builder = sse ? builder.sseTransport(url()) : builder.streamableHttpTransport(url());
            return builder.timeout(TIMEOUT).initializationTimeout(TIMEOUT);
        }

        private McpClientWrapper client(boolean async) {
            return buildClient(clientBuilder().httpRequestCustomizer(customizer()), async);
        }

        private void handle(HttpExchange exchange) throws IOException {
            try {
                String authorization = exchange.getRequestHeaders().getFirst("Authorization");
                if (authorization == null) {
                    authorization = "<missing>";
                }
                if (exchange.getRequestMethod().equals("GET")) {
                    requests.add(new Request("GET", authorization));
                    getReceived.countDown();
                    if (sse) {
                        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                        exchange.sendResponseHeaders(200, 0);
                        eventStream = exchange.getResponseBody();
                        writeEvent("endpoint", "/messages");
                        try {
                            closed.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    } else {
                        exchange.sendResponseHeaders(405, -1);
                    }
                    return;
                }
                JsonNode request = mapper.readTree(exchange.getRequestBody());
                String method = request.path("method").asText();
                requests.add(new Request(method, authorization));
                if (!request.has("id")) {
                    exchange.sendResponseHeaders(202, -1);
                    return;
                }
                Object result;
                if (method.equals("initialize")) {
                    result =
                            Map.of(
                                    "protocolVersion",
                                            request.path("params").path("protocolVersion").asText(),
                                    "capabilities", Map.of("tools", Map.of()),
                                    "serverInfo", Map.of("name", "local", "version", "1.0"));
                } else if (method.equals("tools/list")) {
                    result =
                            Map.of(
                                    "tools",
                                    List.of(
                                            Map.of(
                                                    "name", "echo",
                                                    "inputSchema", Map.of("type", "object"),
                                                    "annotations", Map.of("readOnlyHint", true))));
                } else if (method.equals("tools/call")) {
                    concurrentCalls.countDown();
                    try {
                        if (!concurrentCalls.await(5, TimeUnit.SECONDS)) {
                            throw new IOException("Concurrent tool calls did not arrive");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException(e);
                    }
                    result =
                            Map.of(
                                    "content",
                                    List.of(Map.of("type", "text", "text", authorization)),
                                    "isError",
                                    false);
                } else {
                    throw new IOException("Unexpected method: " + method);
                }
                byte[] bytes =
                        mapper.writeValueAsBytes(
                                Map.of(
                                        "jsonrpc",
                                        "2.0",
                                        "id",
                                        request.get("id"),
                                        "result",
                                        result));
                if (sse) {
                    exchange.sendResponseHeaders(202, -1);
                    writeEvent("message", new String(bytes, StandardCharsets.UTF_8));
                } else {
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            } finally {
                exchange.close();
            }
        }

        private void writeEvent(String type, String data) throws IOException {
            synchronized (eventStream) {
                eventStream.write(
                        ("event: " + type + "\ndata: " + data + "\n\n")
                                .getBytes(StandardCharsets.UTF_8));
                eventStream.flush();
            }
        }

        @Override
        public void close() {
            closed.countDown();
            server.stop(0);
            executor.shutdownNow();
        }
    }
}
