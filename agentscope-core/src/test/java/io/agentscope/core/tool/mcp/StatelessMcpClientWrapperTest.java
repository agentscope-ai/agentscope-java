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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.tool.Toolkit;
import io.modelcontextprotocol.client.transport.McpHttpClientTransportAuthorizationException;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

class StatelessMcpClientWrapperTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private final ObjectMapper mapper = new ObjectMapper();
    private final ExecutorService workers = Executors.newCachedThreadPool();
    private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    private final List<String> versions = new CopyOnWriteArrayList<>();
    private final CountDownLatch started = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private HttpServer server;
    private volatile boolean hold;
    private volatile boolean fail;
    private volatile boolean issueSession;
    private volatile boolean stallDelete;
    private volatile boolean sendDeleteHeaders;
    private final CountDownLatch streamStarted = new CountDownLatch(1);
    private final CountDownLatch deleteClosed = new CountDownLatch(1);
    private final CountDownLatch streamClosed = new CountDownLatch(1);
    private final List<String> deleteTenants = new CopyOnWriteArrayList<>();
    private final List<String> deletedSessions = new CopyOnWriteArrayList<>();
    private final Queue<String> cursors = new ConcurrentLinkedQueue<>();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(workers);
        server.createContext("/mcp", this::handle);
        server.start();
    }

    @AfterEach
    void stop() {
        release.countDown();
        server.stop(0);
        workers.shutdownNow();
    }

    private McpClientBuilder builder() {
        return McpClientBuilder.create("sample")
                .streamableHttpTransport(
                        "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp")
                .stateless(true)
                .timeout(TIMEOUT);
    }

    private static McpTransportContext identity(String tenant) {
        return McpTransportContext.create(Map.of("tenant", tenant));
    }

    private McpClientBuilder authenticated() {
        return builder()
                .httpRequestCustomizer(
                        (request, method, uri, body, context) ->
                                request.header("X-Tenant", String.valueOf(context.get("tenant"))));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void eachCallUsesFreshTransportAndSubscriptionContextWithoutHandshake(boolean async) {
        var transports = new AtomicInteger();
        var builder =
                authenticated()
                        .protocolVersions("2025-06-18")
                        .customizeStreamableHttpClient(http -> transports.incrementAndGet());
        try (var client = async ? builder.buildAsync().block(TIMEOUT) : builder.buildSync()) {
            var call = client.callTool("echo", Map.of("arg", "ok"), Map.of("trace", "abc"));
            for (String tenant : List.of("alice", "bob")) {
                var result =
                        call.contextWrite(c -> c.put(McpTransportContext.KEY, identity(tenant)))
                                .block(TIMEOUT);
                assertEquals(tenant, ((McpSchema.TextContent) result.content().get(0)).text());
            }
            assertEquals(2, transports.get());
            assertEquals("abc", requests.get(0).at("/params/_meta/trace").asText());
            assertEquals("ok", requests.get(0).at("/params/arguments/arg").asText());
            assertEquals(List.of("tools/call", "tools/call"), methods());
            assertEquals(List.of("2025-06-18", "2025-06-18"), versions);
        }
    }

    @Test
    void registrationFetchesAllPagesOnceAndDoesNotCacheAcrossOperations() {
        cursors.add("more");
        try (var client = builder().buildSync()) {
            var toolkit = new Toolkit();
            toolkit.registerMcpClient(client).block(TIMEOUT);
            assertTrue(client.isInitialized());
            assertEquals(2, toolkit.getToolNames().size());
            assertEquals(List.of("tools/list", "tools/list"), methods());
            assertEquals("more", requests.get(1).at("/params/cursor").asText());
            cursors.add("more");
            assertEquals(2, client.listTools().block(TIMEOUT).size());
            assertEquals(4, requests.size());
        }
    }

    @Test
    void cancellationDoesNotInterruptAnotherWaiterOrLeakAcrossTenants() throws Exception {
        hold = true;
        try (var client = authenticated().buildSync()) {
            var alice = identity("alice");
            var discovery =
                    client.listTools().contextWrite(c -> c.put(McpTransportContext.KEY, alice));
            var first = discovery.toFuture();
            assertTrue(started.await(5, TimeUnit.SECONDS));
            var second = discovery.toFuture();
            var bob =
                    client.listTools()
                            .contextWrite(c -> c.put(McpTransportContext.KEY, identity("bob")))
                            .toFuture();
            assertTrue(first.cancel(true));
            release.countDown();
            assertEquals("alice", second.get(5, TimeUnit.SECONDS).get(0).name());
            assertEquals("bob", bob.get(5, TimeUnit.SECONDS).get(0).name());
            assertEquals(2, requests.size());
            assertNull(client.getCachedTool("alice"));
        }
    }

    @Test
    void unscopedDynamicCredentialsNeverShareDiscovery() throws Exception {
        hold = true;
        var tenant = new AtomicReference<>("alice");
        try (var client =
                builder()
                        .httpRequestCustomizer(
                                (request, method, uri, body, context) ->
                                        request.header("X-Tenant", tenant.get()))
                        .buildSync()) {
            var discovery = client.listTools();
            var alice = discovery.toFuture();
            assertTrue(started.await(5, TimeUnit.SECONDS));
            tenant.set("bob");
            var bob = discovery.toFuture();
            release.countDown();
            assertEquals("alice", alice.get(5, TimeUnit.SECONDS).get(0).name());
            assertEquals("bob", bob.get(5, TimeUnit.SECONDS).get(0).name());
            assertEquals(2, requests.size());
        }
    }

    @Test
    void concurrentSubscribersWithStaticHeadersUseOneDiscovery() throws Exception {
        hold = true;
        var builder = builder().header("X-Tenant", "alice");
        try (var client = builder.buildSync()) {
            builder.header("X-Tenant", "bob");
            var barrier = new CyclicBarrier(10);
            var batches =
                    IntStream.range(0, 10)
                            .mapToObj(
                                    i ->
                                            workers.submit(
                                                    () -> {
                                                        barrier.await(5, TimeUnit.SECONDS);
                                                        return IntStream.range(0, 10)
                                                                .mapToObj(
                                                                        j ->
                                                                                client.listTools()
                                                                                        .toFuture())
                                                                .toList();
                                                    }))
                            .toList();
            assertTrue(started.await(5, TimeUnit.SECONDS));
            for (var batch : batches) {
                var waiters = batch.get(5, TimeUnit.SECONDS);
                for (int i = 1; i < waiters.size(); i++) {
                    assertTrue(waiters.get(i).cancel(true));
                }
            }
            release.countDown();
            for (var batch : batches) {
                assertEquals("alice", batch.get().get(0).get(5, TimeUnit.SECONDS).get(0).name());
            }
            assertEquals(1, requests.size());
        }
    }

    @Test
    void joiningWaiterSurvivesLastCancellationDuringOnSubscribe() throws Exception {
        hold = true;
        try (var client = builder().buildSync()) {
            var first = client.listTools().toFuture();
            assertTrue(started.await(5, TimeUnit.SECONDS));
            // Reproduce the gap between looking up the discovery and subscribing to it.
            var second = client.listTools().doOnSubscribe(ignored -> first.cancel(true)).toFuture();
            var third = client.listTools().toFuture();
            release.countDown();
            assertTrue(first.isCancelled());
            assertEquals("echo", second.get(5, TimeUnit.SECONDS).get(0).name());
            assertEquals("echo", third.get(5, TimeUnit.SECONDS).get(0).name());
            assertEquals(1, requests.size());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cancellingRegistrationDoesNotCloseAnotherWaiter(boolean direct) throws Exception {
        hold = true;
        try (var client = builder().buildSync()) {
            var owner = new Toolkit();
            var other = new Toolkit();
            var first = owner.registerMcpClient(client).toFuture();
            assertTrue(started.await(5, TimeUnit.SECONDS));
            var survivor = direct ? client.listTools().then() : other.registerMcpClient(client);
            var waiting = survivor.toFuture();
            assertTrue(first.cancel(true));
            release.countDown();
            waiting.get(5, TimeUnit.SECONDS);
            assertTrue(owner.getToolNames().isEmpty());
            assertEquals(direct ? 0 : 1, other.getToolNames().size());
            assertEquals(1, requests.size());
        }
    }

    @Test
    void failedRegistrationReleasesItsClaimAndAllowsRetry() {
        var toolkit = new Toolkit();
        try (var client = builder().buildSync()) {
            fail = true;
            assertThrows(
                    McpHttpClientTransportAuthorizationException.class,
                    () -> toolkit.registerMcpClient(client).block(TIMEOUT));
            fail = false;
            toolkit.registerMcpClient(client).block(TIMEOUT);
            assertEquals(1, toolkit.getToolNames().size());
            toolkit.removeMcpClient(client.getName()).block(TIMEOUT);
            assertThrows(IllegalStateException.class, () -> client.listTools().block(TIMEOUT));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"a,a", "a,b,a"})
    void cyclicPaginationStopsBeforeFollowingARepeatedCursor(String sequence) {
        var values = List.of(sequence.split(","));
        cursors.addAll(values);
        try (var client = builder().buildSync()) {
            var error =
                    assertThrows(
                            IllegalStateException.class, () -> client.listTools().block(TIMEOUT));
            assertTrue(error.getMessage().contains("cursor"));
            assertEquals(values.size(), requests.size());
            assertEquals(1, client.listTools().block(TIMEOUT).size());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void immediateCancellationDoesNotOpenATransport(boolean shared) {
        var opened = new AtomicInteger();
        try (var client =
                builder()
                        .customizeStreamableHttpClient(http -> opened.incrementAndGet())
                        .buildSync()) {
            var context = shared ? identity("alice") : McpTransportContext.EMPTY;
            var discovery =
                    client.listTools()
                            .contextWrite(ctx -> ctx.put(McpTransportContext.KEY, context));
            discovery.doOnSubscribe(subscription -> subscription.cancel()).subscribe();
            assertEquals(0, opened.get());
            assertEquals(1, discovery.block(TIMEOUT).size());
            assertEquals(1, opened.get());
        }
    }

    @Test
    void serverSessionIsReleasedAfterSuccessAndPaginationError() {
        issueSession = true;
        try (var client = authenticated().buildSync()) {
            client.callTool("echo", Map.of())
                    .contextWrite(ctx -> ctx.put(McpTransportContext.KEY, identity("alice")))
                    .block(TIMEOUT);
            assertEquals(List.of("test-session"), deletedSessions);
            cursors.addAll(List.of("repeat", "repeat"));
            var discovery =
                    client.listTools()
                            .contextWrite(ctx -> ctx.put(McpTransportContext.KEY, identity("bob")));
            assertThrows(IllegalStateException.class, () -> discovery.block(TIMEOUT));
            assertEquals(List.of("test-session", "test-session"), deletedSessions);
            assertEquals(List.of("alice", "bob"), deleteTenants);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void stalledDeleteReleasesOpenEventStreamAndPreservesCall(boolean sendHeaders)
            throws Exception {
        issueSession = true;
        stallDelete = true;
        sendDeleteHeaders = sendHeaders;
        try (var client = builder().timeout(Duration.ofSeconds(1)).buildSync()) {
            var result = client.callTool("echo", Map.of()).block(Duration.ofSeconds(4));
            assertEquals("echo", ((McpSchema.TextContent) result.content().get(0)).text());
            assertEquals(List.of("test-session"), deletedSessions);
            assertTrue(streamClosed.await(2, TimeUnit.SECONDS), "SDK event stream still open");
            if (sendHeaders) {
                assertTrue(deleteClosed.await(2, TimeUnit.SECONDS), "DELETE response still open");
            }
        }
    }

    @Test
    void deleteFailureDoesNotReplaceSuccessfulCallOrPaginationError() {
        issueSession = true;
        try (var client =
                builder()
                        .httpRequestCustomizer(
                                (request, method, uri, body, context) -> {
                                    if ("DELETE".equals(method)) {
                                        throw new IllegalStateException("cleanup failed");
                                    }
                                })
                        .buildSync()) {
            var result = client.callTool("echo", Map.of()).block(TIMEOUT);
            assertEquals("echo", ((McpSchema.TextContent) result.content().get(0)).text());
            cursors.addAll(List.of("a", "a"));
            var error =
                    assertThrows(
                            IllegalStateException.class, () -> client.listTools().block(TIMEOUT));
            assertTrue(error.getMessage().contains("cursor"));
        }
    }

    @Test
    void synchronousCloseFailurePreservesOriginalError() {
        var transport = mock(McpClientTransport.class);
        var original = new IllegalArgumentException("request failed");
        when(transport.connect(any())).thenReturn(Mono.empty());
        when(transport.sendMessage(any())).thenReturn(Mono.error(original));
        when(transport.closeGracefully()).thenThrow(new IllegalStateException("close failed"));
        try (var client =
                new StatelessMcpClientWrapper(
                        "sample", () -> transport, TIMEOUT, List.of(), false)) {
            assertSame(
                    original,
                    assertThrows(
                            IllegalArgumentException.class,
                            () -> client.callTool("echo", Map.of()).block(TIMEOUT)));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void stalledCleanupIsCancelledAfterFailureOrLastWaiterCancellation(boolean cancel) {
        var transport = mock(McpClientTransport.class);
        var cleanup = Sinks.<Void>empty();
        var original = new IllegalArgumentException("request failed");
        when(transport.connect(any())).thenReturn(Mono.empty());
        when(transport.sendMessage(any())).thenReturn(cancel ? Mono.empty() : Mono.error(original));
        when(transport.closeGracefully()).thenReturn(cleanup.asMono());
        try (var client =
                new StatelessMcpClientWrapper(
                        "sample", () -> transport, TIMEOUT, List.of(), false)) {
            if (cancel) {
                StepVerifier.withVirtualTime(
                                () -> {
                                    var waiter = client.listTools().toFuture();
                                    assertTrue(waiter.cancel(true));
                                    assertEquals(1, cleanup.currentSubscriberCount());
                                    return Mono.delay(TIMEOUT).then();
                                })
                        .thenAwait(TIMEOUT)
                        .expectComplete()
                        .verify(Duration.ofSeconds(2));
            } else {
                StepVerifier.withVirtualTime(() -> client.callTool("echo", Map.of()))
                        .thenAwait(TIMEOUT)
                        .expectErrorMatches(error -> error == original)
                        .verify(Duration.ofSeconds(2));
            }
            assertEquals(0, cleanup.currentSubscriberCount());
        }
    }

    @Test
    void closeRacingWithResponseReleasesTransportOnce() throws Exception {
        var transport = mock(McpClientTransport.class);
        var handler =
                new AtomicReference<
                        Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>>>();
        var request = new AtomicReference<McpSchema.JSONRPCRequest>();
        var closes = new AtomicInteger();
        when(transport.connect(any()))
                .thenAnswer(
                        invocation -> {
                            handler.set(invocation.getArgument(0));
                            return Mono.empty();
                        });
        when(transport.sendMessage(any()))
                .thenAnswer(
                        invocation -> {
                            request.set(invocation.getArgument(0));
                            return Mono.empty();
                        });
        when(transport.unmarshalFrom(any(), any()))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(transport.closeGracefully()).thenReturn(Mono.fromRunnable(closes::incrementAndGet));
        var client =
                new StatelessMcpClientWrapper("sample", () -> transport, TIMEOUT, List.of(), false);
        var first = client.listTools().toFuture();
        var second = client.listTools().toFuture();
        var response =
                new McpSchema.JSONRPCResponse(
                        "2.0",
                        request.get().id(),
                        new McpSchema.ListToolsResult(List.of(), null, null),
                        null);
        var barrier = new CyclicBarrier(2);
        var reply =
                workers.submit(
                        () -> {
                            barrier.await(5, TimeUnit.SECONDS);
                            return handler.get().apply(Mono.just(response)).block(TIMEOUT);
                        });
        barrier.await(5, TimeUnit.SECONDS);
        client.close();
        reply.get(5, TimeUnit.SECONDS);
        for (var waiter : List.of(first, second)) {
            try {
                assertEquals(List.of(), waiter.get(5, TimeUnit.SECONDS));
            } catch (ExecutionException error) {
                assertTrue(error.getCause() instanceof IllegalStateException);
            }
        }
        assertEquals(first.isCompletedExceptionally(), second.isCompletedExceptionally());
        assertEquals(1, closes.get());
        assertThrows(IllegalStateException.class, () -> client.listTools().block(TIMEOUT));
    }

    @Test
    void onlyLastWaiterCancelsTransportAndCloseReleasesPendingCallsOnce() {
        var transport = mock(McpClientTransport.class);
        var closes = new AtomicInteger();
        when(transport.connect(any())).thenReturn(Mono.empty());
        when(transport.sendMessage(any())).thenReturn(Mono.empty());
        when(transport.closeGracefully()).thenReturn(Mono.fromRunnable(closes::incrementAndGet));

        var client =
                new StatelessMcpClientWrapper("sample", () -> transport, TIMEOUT, List.of(), false);
        var first = client.listTools().toFuture();
        var second = client.listTools().toFuture();
        assertTrue(first.cancel(true));
        assertEquals(0, closes.get());
        assertTrue(second.cancel(true));
        assertEquals(1, closes.get());
        var pending = client.callTool("echo", Map.of()).toFuture();
        client.close();
        client.close();
        assertTrue(pending.isCompletedExceptionally());
        assertEquals(2, closes.get());
    }

    @Test
    void timeoutAppliesToAllPagesTogetherAndReleasesTransport() {
        var transport = mock(McpClientTransport.class);
        var closes = new AtomicInteger();
        var pages = new AtomicInteger();
        var handler =
                new AtomicReference<
                        Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>>>();
        when(transport.connect(any()))
                .thenAnswer(
                        invocation -> {
                            handler.set(invocation.getArgument(0));
                            return Mono.empty();
                        });
        when(transport.sendMessage(any()))
                .thenAnswer(
                        invocation -> {
                            McpSchema.JSONRPCRequest request = invocation.getArgument(0);
                            var page =
                                    new McpSchema.ListToolsResult(
                                            List.of(),
                                            pages.incrementAndGet() == 1 ? "next" : null,
                                            null);
                            var response =
                                    new McpSchema.JSONRPCResponse("2.0", request.id(), page, null);
                            return Mono.delay(Duration.ofSeconds(6))
                                    .then(
                                            Mono.defer(
                                                    () -> handler.get().apply(Mono.just(response))))
                                    .then();
                        });
        when(transport.unmarshalFrom(any(), any()))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(transport.closeGracefully()).thenReturn(Mono.fromRunnable(closes::incrementAndGet));
        try (var client =
                new StatelessMcpClientWrapper(
                        "sample", () -> transport, TIMEOUT, List.of(), false)) {
            StepVerifier.withVirtualTime(client::listTools)
                    .thenAwait(Duration.ofSeconds(12))
                    .expectError(TimeoutException.class)
                    .verify(TIMEOUT);
            assertEquals(2, pages.get());
            assertEquals(1, closes.get());
        }
    }

    @Test
    void lastCancellationAndFailureBothAllowFreshDiscovery() throws Exception {
        hold = true;
        try (var client = builder().buildSync()) {
            var pending = client.listTools().toFuture();
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertTrue(pending.cancel(true));
            fail = true;
            release.countDown();
            assertThrows(
                    McpHttpClientTransportAuthorizationException.class,
                    () -> client.listTools().block(TIMEOUT));
            fail = false;
            assertEquals("echo", client.listTools().block(TIMEOUT).get(0).name());
            assertEquals(3, requests.size());
        }
    }

    @Test
    void closingAlsoStopsOutstandingAndPreviouslyAssembledOperations() throws Exception {
        hold = true;
        var client = builder().buildSync();
        var call = client.callTool("echo", Map.of());
        var inFlight = client.listTools().toFuture();
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS));
        } finally {
            client.close();
        }
        assertTrue(inFlight.isCompletedExceptionally());
        assertFalse(client.isInitialized());
        assertThrows(IllegalStateException.class, () -> call.block(TIMEOUT));
        assertThrows(IllegalStateException.class, () -> client.initialize().block(TIMEOUT));
        assertEquals(1, requests.size());
    }

    @Test
    void rejectsOtherTransportsAndPreservesStatefulDefault() {
        assertThrows(
                IllegalStateException.class,
                () ->
                        McpClientBuilder.create("stdio")
                                .stdioTransport("unused")
                                .stateless(true)
                                .buildSync());
        assertThrows(
                IllegalStateException.class,
                () ->
                        McpClientBuilder.create("sse")
                                .stateless(true)
                                .sseTransport("http://localhost/sse")
                                .buildAsync()
                                .block(TIMEOUT));
        assertThrows(
                IllegalStateException.class,
                () -> builder().asyncElicitation(request -> Mono.empty()).buildSync());
        try (var client = builder().stateless(false).buildSync()) {
            assertTrue(client instanceof McpSyncClientWrapper);
            assertThrows(IllegalStateException.class, () -> client.listTools().block(TIMEOUT));
        }
    }

    private List<String> methods() {
        return requests.stream().map(r -> r.path("method").asText()).toList();
    }

    private void writeUntilClosed(HttpExchange exchange, CountDownLatch closed)
            throws InterruptedException {
        byte[] ping = ": ping\n\n".getBytes(StandardCharsets.UTF_8);
        try {
            while (!release.await(20, TimeUnit.MILLISECONDS)) {
                exchange.getResponseBody().write(ping);
                exchange.getResponseBody().flush();
            }
        } catch (IOException disconnected) {
            closed.countDown();
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            if ("DELETE".equals(exchange.getRequestMethod())) {
                deletedSessions.add(exchange.getRequestHeaders().getFirst("Mcp-Session-Id"));
                deleteTenants.add(exchange.getRequestHeaders().getFirst("X-Tenant"));
                if (stallDelete) {
                    if (sendDeleteHeaders) {
                        exchange.sendResponseHeaders(200, 0);
                        writeUntilClosed(exchange, deleteClosed);
                    } else {
                        release.await(7, TimeUnit.SECONDS);
                    }
                    return;
                }
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            if (stallDelete && "GET".equals(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                streamStarted.countDown();
                writeUntilClosed(exchange, streamClosed);
                return;
            }
            if (!"POST".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            JsonNode request = mapper.readTree(exchange.getRequestBody());
            requests.add(request);
            versions.add(exchange.getRequestHeaders().getFirst("MCP-Protocol-Version"));
            String tenant = exchange.getRequestHeaders().getFirst("X-Tenant");
            String name = tenant == null ? "echo" : tenant;
            started.countDown();
            if (hold && !release.await(8, TimeUnit.SECONDS)) {
                throw new IOException("Discovery timed out");
            }
            if (fail) {
                exchange.sendResponseHeaders(403, -1);
                return;
            }
            Object result;
            switch (request.path("method").asText()) {
                case "tools/list" -> {
                    boolean next = request.at("/params/cursor").isTextual();
                    var tools =
                            List.of(
                                    Map.of(
                                            "name",
                                            next ? "page2" : name,
                                            "inputSchema",
                                            Map.of("type", "object")));
                    String cursor = cursors.poll();
                    result =
                            cursor != null
                                    ? Map.of("tools", tools, "nextCursor", cursor)
                                    : Map.of("tools", tools);
                }
                case "tools/call" ->
                        result = Map.of("content", List.of(Map.of("type", "text", "text", name)));
                default -> {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
            }
            byte[] bytes =
                    mapper.writeValueAsBytes(
                            Map.of("jsonrpc", "2.0", "id", request.get("id"), "result", result));
            if (issueSession) {
                exchange.getResponseHeaders().set("Mcp-Session-Id", "test-session");
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            if (stallDelete && !streamStarted.await(3, TimeUnit.SECONDS)) {
                throw new IOException("GET did not start");
            }
            exchange.getResponseBody().write(bytes);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }
}
