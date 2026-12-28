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

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.modelcontextprotocol.client.transport.McpHttpClientTransportAuthorizationException;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpTransportSessionNotFoundException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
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
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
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
    private volatile int deleteStatus = 204;
    private volatile boolean stallDelete;
    private volatile boolean sendDeleteHeaders;
    private final List<String> requestUris = new CopyOnWriteArrayList<>();
    private final List<String> httpMethods = new CopyOnWriteArrayList<>();
    private final List<Integer> ports = new CopyOnWriteArrayList<>();
    private volatile boolean streamPost;
    private volatile int invalidSessionStatus;
    private final CountDownLatch firstPages = new CountDownLatch(2);
    private final CountDownLatch deleteStarted = new CountDownLatch(1);
    private final CountDownLatch invalidDeletes = new CountDownLatch(2);
    private final List<String> invalidDeleteHeaders = new CopyOnWriteArrayList<>();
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
        var clients = new AtomicInteger();
        var builder =
                authenticated()
                        .protocolVersions("2025-06-18")
                        .customizeStreamableHttpClient(http -> clients.incrementAndGet());
        try (var client = async ? builder.buildAsync().block(TIMEOUT) : builder.buildSync()) {
            var call = client.callTool("echo", Map.of("arg", "ok"), Map.of("trace", "abc"));
            for (String tenant : List.of("alice", "bob")) {
                var result =
                        call.contextWrite(c -> c.put(McpTransportContext.KEY, identity(tenant)))
                                .block(TIMEOUT);
                assertEquals(tenant, ((McpSchema.TextContent) result.content().get(0)).text());
            }
            assertEquals(1, clients.get());
            assertEquals(List.of("POST", "POST"), httpMethods);
            assertEquals("abc", requests.get(0).at("/params/_meta/trace").asText());
            assertEquals("ok", requests.get(0).at("/params/arguments/arg").asText());
            assertEquals(List.of("tools/call", "tools/call"), methods());
            assertEquals(List.of("2025-06-18", "2025-06-18"), versions);
        }
    }

    @Test
    void reusesConnectionsAcrossCallsAndDeletes() {
        issueSession = true;
        try (var client = builder().buildSync()) {
            for (int i = 0; i < 12; i++) {
                client.callTool("echo", Map.of()).block(TIMEOUT);
            }
            assertEquals(12, deletedSessions.size());
            assertEquals(24, httpMethods.size());
            // A fresh client for either POST or DELETE would require at least 12 connections.
            assertTrue(new HashSet<>(ports).size() < 12, ports::toString);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 404})
    void invalidatedSessionsRetainTheirOwnTenantDuringConcurrentCleanup(int status)
            throws Exception {
        invalidSessionStatus = status;
        hold = true;
        var builds = new AtomicInteger();
        try (var client =
                authenticated()
                        .customizeStreamableHttpClient(b -> builds.incrementAndGet())
                        .buildSync()) {
            var calls =
                    List.of("alice", "bob").stream()
                            .map(
                                    tenant ->
                                            client.listTools()
                                                    .contextWrite(
                                                            ctx ->
                                                                    ctx.put(
                                                                            McpTransportContext.KEY,
                                                                            identity(tenant)))
                                                    .toFuture())
                            .toList();
            assertTrue(firstPages.await(5, TimeUnit.SECONDS));
            release.countDown();
            for (var call : calls) {
                var error =
                        assertThrows(ExecutionException.class, () -> call.get(5, TimeUnit.SECONDS));
                assertTrue(error.getCause() instanceof McpTransportSessionNotFoundException);
            }
            assertTrue(invalidDeletes.await(5, TimeUnit.SECONDS));
            assertEquals(
                    List.of("session-alice/alice", "session-bob/bob"),
                    invalidDeleteHeaders.stream().sorted().toList());
            assertEquals(6, httpMethods.size());
            assertEquals(1, builds.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void requestCallbacksStayOffNonBlockingThreads(boolean async) {
        issueSession = true;
        var callbacks = new CopyOnWriteArrayList<String>();
        var builder =
                builder()
                        .httpRequestCustomizer(
                                (request, method, uri, body, ctx) ->
                                        callbacks.add(
                                                method + "/" + Schedulers.isInNonBlockingThread()));
        try (var client = async ? builder.buildAsync().block(TIMEOUT) : builder.buildSync()) {
            client.listTools().subscribeOn(Schedulers.parallel()).block(TIMEOUT);
            assertEquals(List.of("POST/false", "DELETE/false"), callbacks);
        }
    }

    @Test
    void asyncBuildMovesClientConfigurationOffNonBlockingThreads() {
        var nonBlocking = new AtomicReference<Boolean>();
        var build =
                builder()
                        .customizeStreamableHttpClient(
                                http -> nonBlocking.set(Schedulers.isInNonBlockingThread()))
                        .buildAsync();
        assertNull(nonBlocking.get());
        try (var client = build.subscribeOn(Schedulers.parallel()).block(TIMEOUT)) {
            assertEquals(Boolean.FALSE, nonBlocking.get());
            assertTrue(client.isStateless());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesEncodedEndpointForPostAndDelete(boolean override) {
        issueSession = true;
        String path = "/mcp/my%20tools%2Fv2?filter=a%26b&pattern=a%2Bb&tag=x&tag=y&flag";
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + path;
        var builder = builder().streamableHttpTransport(url + "&%6Bey=old");
        if (override) {
            builder.queryParam("key", "a&b+c");
        }
        String expected = path + (override ? "&key=a%26b%2Bc" : "&%6Bey=old");
        try (var client = builder.buildSync()) {
            assertEquals(1, client.listTools().block(TIMEOUT).size());
            assertEquals(List.of("POST", "DELETE"), httpMethods);
            assertEquals(List.of(expected, expected), requestUris);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void stoppingDiscoveryDuringPagePreparationPreventsPostAfterDelete(boolean close)
            throws Exception {
        issueSession = true;
        stallDelete = true;
        sendDeleteHeaders = true;
        cursors.add("next");
        var preparing = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        var builder =
                builder()
                        .httpRequestCustomizer(
                                (request, method, uri, body, context) -> {
                                    if ("POST".equals(method) && body.contains("next")) {
                                        preparing.countDown();
                                        try {
                                            resume.await(8, TimeUnit.SECONDS);
                                        } catch (InterruptedException e) {
                                            Thread.currentThread().interrupt();
                                        } finally {
                                            finished.countDown();
                                        }
                                    }
                                });
        try (var client = builder.buildSync()) {
            var discovery =
                    client.listTools()
                            .contextWrite(
                                    ctx -> ctx.put(McpTransportContext.KEY, identity("alice")));
            var pending = discovery.toFuture();
            assertTrue(preparing.await(5, TimeUnit.SECONDS));
            if (close) {
                client.close();
                assertTrue(pending.isCompletedExceptionally());
            } else {
                assertTrue(pending.cancel(true));
            }
            // The SDK waits for DELETE before disposing its own POST subscription.
            assertTrue(deleteStarted.await(5, TimeUnit.SECONDS));
            resume.countDown();
            assertTrue(finished.await(2, TimeUnit.SECONDS));
            assertTrue(deleteClosed.await(4, TimeUnit.SECONDS));
            assertEquals(List.of("POST", "DELETE"), httpMethods);
            if (!close) {
                stallDelete = false;
                assertEquals(1, discovery.block(TIMEOUT).size());
                assertEquals(List.of("POST", "DELETE", "POST", "DELETE"), httpMethods);
            }
        } finally {
            resume.countDown();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {404, 405, 500})
    void unexpectedDeleteStatusWarnsWithoutReplacingResultOrError(int status) {
        issueSession = true;
        deleteStatus = status;
        var logger = (Logger) LoggerFactory.getLogger(McpClientBuilder.class);
        var events = new ListAppender<ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try (var client = builder().buildSync()) {
            var result = client.callTool("echo", Map.of()).block(TIMEOUT);
            assertEquals("echo", ((McpSchema.TextContent) result.content().get(0)).text());
            cursors.addAll(List.of("loop", "loop"));
            var error =
                    assertThrows(
                            IllegalStateException.class, () -> client.listTools().block(TIMEOUT));
            assertTrue(error.getMessage().contains("cursor"));
            assertEquals(2, deletedSessions.size());
            var warnings =
                    events.list.stream()
                            .filter(e -> e.getLevel() == Level.WARN)
                            .map(ILoggingEvent::getFormattedMessage)
                            .toList();
            assertEquals(status == 500 ? 2 : 0, warnings.size());
            for (String warning : warnings) {
                assertTrue(warning.contains("500"));
                assertFalse(warning.contains("test-session"));
            }
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
    }

    @Test
    void stalledDeleteCustomizerCannotKeepPostStreamOpen() throws Exception {
        issueSession = true;
        streamPost = true;
        var entered = new CountDownLatch(1);
        try (var client =
                builder()
                        .timeout(Duration.ofSeconds(1))
                        .httpRequestCustomizer(
                                (request, method, uri, body, ctx) -> {
                                    if ("DELETE".equals(method)) {
                                        entered.countDown();
                                        try {
                                            release.await(8, TimeUnit.SECONDS);
                                        } catch (InterruptedException interrupted) {
                                            Thread.currentThread().interrupt();
                                        }
                                    }
                                })
                        .buildSync()) {
            var result = client.callTool("echo", Map.of()).block(Duration.ofSeconds(4));
            assertEquals("echo", ((McpSchema.TextContent) result.content().get(0)).text());
            assertEquals(0, entered.getCount());
            assertTrue(streamClosed.await(2, TimeUnit.SECONDS), "POST event stream still open");
            assertEquals(List.of("POST"), httpMethods);
        } finally {
            release.countDown();
        }
    }

    @Test
    void closingAndCancellingDuringDeleteReleaseBothExchangesOnce() throws Exception {
        streamPost = true;
        issueSession = true;
        stallDelete = true;
        sendDeleteHeaders = true;
        try (var client = authenticated().buildSync()) {
            var call =
                    client.callTool("echo", Map.of())
                            .contextWrite(
                                    ctx -> ctx.put(McpTransportContext.KEY, identity("alice")))
                            .toFuture();
            assertTrue(deleteStarted.await(5, TimeUnit.SECONDS));
            call.cancel(true);
            client.close();
            assertTrue(streamClosed.await(4, TimeUnit.SECONDS));
            assertTrue(deleteClosed.await(4, TimeUnit.SECONDS));
            assertEquals(List.of("POST", "DELETE"), httpMethods);
            assertEquals(List.of("alice"), deleteTenants);
        }
    }

    @Test
    void closingOneToolkitClosesTheClientSharedByBoth() {
        var first = new Toolkit();
        var second = new Toolkit();
        try (var client = builder().buildSync()) {
            first.registerMcpClient(client).block(TIMEOUT);
            second.registerMcpClient(client).block(TIMEOUT);
            var tool = second.getTool(second.getToolNames().iterator().next());
            first.closeMcpClients();
            assertFalse(client.isInitialized());
            var result = tool.callAsync(ToolCallParam.builder().build()).block(TIMEOUT);
            assertTrue(((TextBlock) result.getOutput().get(0)).getText().contains("closed"));
            assertEquals(List.of("tools/list", "tools/list"), methods());
            second.closeMcpClients();
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(
            strings = {
                "",
                " ",
                "/mcp",
                "http://",
                "ftp://example.org",
                "https://a:99999",
                "http://localhost:0/mcp",
                "https://bad host"
            })
    void rejectsInvalidStatelessUrl(String url) {
        assertInvalid(builder().streamableHttpTransport(url));
    }

    @Test
    void rejectsInvalidStatelessTimeout() {
        assertInvalid(builder().timeout(null));
        assertInvalid(builder().timeout(Duration.ZERO));
        assertInvalid(builder().timeout(Duration.ofSeconds(-1)));
    }

    private static void assertInvalid(McpClientBuilder builder) {
        assertThrows(IllegalArgumentException.class, builder::buildSync);
        StepVerifier.create(builder.buildAsync())
                .expectError(IllegalArgumentException.class)
                .verify(TIMEOUT);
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
    void immediateCancellationDoesNotSendARequest(boolean shared) {
        try (var client = builder().httpRequestCustomizer((r, m, u, b, c) -> {}).buildSync()) {
            var context = shared ? identity("alice") : McpTransportContext.EMPTY;
            var discovery =
                    client.listTools()
                            .contextWrite(ctx -> ctx.put(McpTransportContext.KEY, context));
            discovery.doOnSubscribe(subscription -> subscription.cancel()).subscribe();
            assertTrue(httpMethods.isEmpty());
            assertEquals(1, discovery.block(TIMEOUT).size());
            assertEquals(List.of("POST"), httpMethods);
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
        streamPost = true;
        sendDeleteHeaders = sendHeaders;
        try (var client = builder().timeout(Duration.ofSeconds(1)).buildSync()) {
            var result = client.callTool("echo", Map.of()).block(Duration.ofSeconds(4));
            assertEquals("echo", ((McpSchema.TextContent) result.content().get(0)).text());
            assertEquals(List.of("test-session"), deletedSessions);
            assertEquals(List.of("POST", "DELETE"), httpMethods);
            assertTrue(streamClosed.await(2, TimeUnit.SECONDS), "POST event stream still open");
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
                        "sample", ctx -> transport, TIMEOUT, List.of(), false)) {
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
                        "sample", ctx -> transport, TIMEOUT, List.of(), false)) {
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
                new StatelessMcpClientWrapper(
                        "sample", ctx -> transport, TIMEOUT, List.of(), false);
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
                new StatelessMcpClientWrapper(
                        "sample", ctx -> transport, TIMEOUT, List.of(), false);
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
                        "sample", ctx -> transport, TIMEOUT, List.of(), false)) {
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
            httpMethods.add(exchange.getRequestMethod());
            requestUris.add(exchange.getRequestURI().toASCIIString());
            ports.add(exchange.getRemoteAddress().getPort());
            if ("DELETE".equals(exchange.getRequestMethod())) {
                exchange.getRequestBody().readAllBytes();
                deletedSessions.add(exchange.getRequestHeaders().getFirst("Mcp-Session-Id"));
                deleteTenants.add(exchange.getRequestHeaders().getFirst("X-Tenant"));
                if (invalidSessionStatus != 0) {
                    invalidDeleteHeaders.add(
                            exchange.getRequestHeaders().getFirst("Mcp-Session-Id")
                                    + "/"
                                    + exchange.getRequestHeaders().getFirst("X-Tenant"));
                    invalidDeletes.countDown();
                }
                if (stallDelete) {
                    if (sendDeleteHeaders) {
                        exchange.sendResponseHeaders(200, 0);
                        deleteStarted.countDown();
                        writeUntilClosed(exchange, deleteClosed);
                    } else {
                        release.await(7, TimeUnit.SECONDS);
                    }
                    return;
                }
                exchange.sendResponseHeaders(deleteStatus, -1);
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
            if (invalidSessionStatus != 0 && !request.at("/params/cursor").isTextual()) {
                firstPages.countDown();
            }
            if (hold && !release.await(8, TimeUnit.SECONDS)) {
                throw new IOException("Discovery timed out");
            }
            if (fail) {
                exchange.sendResponseHeaders(403, -1);
                return;
            }
            if (invalidSessionStatus != 0 && request.at("/params/cursor").isTextual()) {
                exchange.sendResponseHeaders(invalidSessionStatus, -1);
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
                    String cursor = invalidSessionStatus == 0 ? cursors.poll() : "next";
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
            if (invalidSessionStatus != 0) {
                exchange.getResponseHeaders().set("Mcp-Session-Id", "session-" + tenant);
            } else if (issueSession) {
                exchange.getResponseHeaders().set("Mcp-Session-Id", "test-session");
            }
            if (streamPost) {
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                var out = exchange.getResponseBody();
                out.write("data: ".getBytes(StandardCharsets.UTF_8));
                out.write(bytes);
                out.write("\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                writeUntilClosed(exchange, streamClosed);
            } else {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }
}
