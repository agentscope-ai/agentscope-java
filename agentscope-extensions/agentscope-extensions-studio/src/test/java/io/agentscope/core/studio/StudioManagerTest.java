/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.core.studio;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.AgentBase;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.PostCallEvent;
import io.agentscope.core.interruption.InterruptContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.tracing.NoopTracer;
import io.agentscope.core.tracing.Tracer;
import io.agentscope.core.tracing.TracerRegistry;
import io.agentscope.core.util.JsonUtils;
import io.socket.client.Manager;
import io.socket.client.Socket;
import io.socket.emitter.Emitter;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;

@DisplayName("StudioManager Tests")
class StudioManagerTest {

    @AfterEach
    void tearDown() {
        // Always clean up after each test
        StudioManager.shutdown();
    }

    @Test
    @DisplayName("init() should return a new builder")
    void testInit() {
        StudioManager.Builder builder = StudioManager.init();
        assertNotNull(builder);
    }

    @Test
    @DisplayName("getClient() should return null before initialization")
    void testGetClientBeforeInit() {
        assertNull(StudioManager.getClient());
    }

    @Test
    @DisplayName("getWebSocketClient() should return null before initialization")
    void testGetWebSocketClientBeforeInit() {
        assertNull(StudioManager.getWebSocketClient());
    }

    @Test
    @DisplayName("getConfig() should return null before initialization")
    void testGetConfigBeforeInit() {
        assertNull(StudioManager.getConfig());
    }

    @Test
    @DisplayName("isInitialized() should return false before initialization")
    void testIsInitializedBeforeInit() {
        assertFalse(StudioManager.isInitialized());
    }

    @Test
    @DisplayName("shutdown() should be safe to call before initialization")
    void testShutdownBeforeInit() {
        // Should not throw
        StudioManager.shutdown();

        assertNull(StudioManager.getClient());
        assertNull(StudioManager.getWebSocketClient());
        assertNull(StudioManager.getConfig());
        assertFalse(StudioManager.isInitialized());
    }

    @Test
    @DisplayName("shutdown() should clear all state")
    void testShutdownClearsState() {
        // This test doesn't actually initialize (to avoid network calls)
        // Just tests that shutdown resets state
        StudioManager.shutdown();

        assertNull(StudioManager.getClient());
        assertNull(StudioManager.getWebSocketClient());
        assertNull(StudioManager.getConfig());
        assertFalse(StudioManager.isInitialized());
    }

    @Test
    @DisplayName("Builder should support method chaining")
    void testBuilderChaining() {
        StudioManager.Builder builder =
                StudioManager.init()
                        .studioUrl("http://localhost:3000")
                        .project("TestProject")
                        .runName("test_run")
                        .maxRetries(5)
                        .reconnectAttempts(3);

        assertNotNull(builder);
    }

    @Test
    @DisplayName("Multiple init() calls should return independent builders")
    void testMultipleInitCalls() {
        StudioManager.Builder builder1 = StudioManager.init();
        StudioManager.Builder builder2 = StudioManager.init();

        assertNotNull(builder1);
        assertNotNull(builder2);
        // They should be different instances
        assertFalse(builder1 == builder2);
    }

    @Test
    @DisplayName("shutdown() should be idempotent")
    void testShutdownIdempotent() {
        // Multiple shutdown calls should be safe
        StudioManager.shutdown();
        StudioManager.shutdown();
        StudioManager.shutdown();

        assertNull(StudioManager.getClient());
        assertFalse(StudioManager.isInitialized());
    }

    @Test
    @DisplayName("shutdown() should unregister the StudioMessageHook it registered")
    void testShutdownRemovesMessageHook() throws Exception {
        List<Hook> hooks = systemHooks();
        long before = countStudioHooks(hooks);
        setClient(mock(StudioClient.class));

        StudioManager.registerMessageHook(StudioManager.getClient());
        StudioManager.registerMessageHook(StudioManager.getClient());

        assertEquals(before + 1, countStudioHooks(hooks));

        StudioManager.shutdown();

        assertEquals(before, countStudioHooks(hooks));
    }

    @Test
    @DisplayName("registerMessageHook() should not add a hook after shutdown")
    void testRegisterMessageHookAfterShutdown() throws Exception {
        List<Hook> hooks = systemHooks();
        long before = countStudioHooks(hooks);
        setClient(mock(StudioClient.class));

        StudioManager.shutdown();
        StudioManager.registerMessageHook(StudioManager.getClient());

        assertEquals(before, countStudioHooks(hooks));
    }

    @Test
    @DisplayName("shutdown() should stop forwarding from hooks held by existing agents")
    void testShutdownDeactivatesHookHeldByExistingAgent() throws Exception {
        StudioClient client = mock(StudioClient.class);
        when(client.pushMessage(any(Msg.class))).thenReturn(Mono.empty());
        setClient(client);
        StudioManager.registerMessageHook(StudioManager.getClient());
        StudioMessageHook agentHook = studioHookOf(new TestAgent());

        StudioManager.shutdown();

        PostCallEvent event = postCallEvent();
        StepVerifier.create(agentHook.onEvent(event)).expectNext(event).verifyComplete();
        verify(client, never()).pushMessage(any(Msg.class));
    }

    @Test
    @DisplayName("registerMessageHook() should reuse one hook and point it at the new client")
    void testRegisterMessageHookReusesHookAndUpdatesClient() throws Exception {
        StudioClient first = mock(StudioClient.class);
        setClient(first);
        StudioManager.registerMessageHook(StudioManager.getClient());
        StudioMessageHook hook = singleStudioHook();
        long count = countStudioHooks(systemHooks());

        StudioClient second = mock(StudioClient.class);
        when(second.pushMessage(any(Msg.class))).thenReturn(Mono.empty());
        setClient(second);
        StudioManager.registerMessageHook(StudioManager.getClient());

        assertEquals(count, countStudioHooks(systemHooks()));
        assertSame(hook, singleStudioHook());
        assertSame(hook, studioHookOf(new TestAgent()));

        PostCallEvent event = postCallEvent();
        StepVerifier.create(hook.onEvent(event)).expectNext(event).verifyComplete();
        verify(second).pushMessage(any(Msg.class));
        verify(first, never()).pushMessage(any(Msg.class));
    }

    @Test
    @DisplayName("registerMessageHook() should restore a hook removed from the registry")
    void testRegisterMessageHookAfterExplicitRemoval() throws Exception {
        setClient(mock(StudioClient.class));
        StudioManager.registerMessageHook(StudioManager.getClient());
        StudioMessageHook hook = singleStudioHook();

        AgentBase.removeSystemHook(hook);
        StudioManager.registerMessageHook(StudioManager.getClient());

        assertSame(hook, singleStudioHook());
        assertSame(hook, studioHookOf(new TestAgent()));
    }

    @Test
    void testOlderInitializationDoesNotBindPendingClient() throws Exception {
        try (LocalStudio first = new LocalStudio();
                LocalStudio older = new LocalStudio();
                LocalStudio newer = new LocalStudio()) {
            CompletableFuture<Void> firstInit = first.initialize();
            first.acknowledgeConnection();
            firstInit.get(5, TimeUnit.SECONDS);
            String firstRunId = StudioManager.getConfig().getRunId();
            Tracer firstTracer = TracerRegistry.get();
            TestAgent agent = new TestAgent();

            CompletableFuture<Void> olderInit = older.initialize();
            CompletableFuture<Void> newerInit = newer.initialize();
            StudioClient newerClient = StudioManager.getClient();
            StudioWebSocketClient newerWsClient = StudioManager.getWebSocketClient();
            String newerRunId = StudioManager.getConfig().getRunId();

            older.acknowledgeConnection();
            older.assertAborted(olderInit);
            assertSame(newerClient, StudioManager.getClient());
            assertSame(newerWsClient, StudioManager.getWebSocketClient());
            assertFalse(newerInit.isDone());
            assertFalse(newerWsClient.isConnected());
            assertSame(firstTracer, TracerRegistry.get());
            older.assertDisconnected();
            agent.call(postCallEvent().getFinalMessage()).block(Duration.ofSeconds(5));
            first.assertMessageRunId(firstRunId);
            assertEquals(0, newer.messages.size());

            newer.acknowledgeConnection();
            newerInit.get(5, TimeUnit.SECONDS);
            assertTrue(newerWsClient.isConnected());
            assertEquals(1, newer.successContinuations.get());
            agent.call(postCallEvent().getFinalMessage()).block(Duration.ofSeconds(5));
            newer.assertMessageRunId(newerRunId);
        }
    }

    @Test
    void testOlderFailureDoesNotShutDownNewerInitialization() throws Exception {
        Sinks.One<Void> connection = Sinks.one();
        try (LocalStudio older = new LocalStudio();
                LocalStudio newer = new LocalStudio()) {
            CompletableFuture<Void> olderInit;
            StudioWebSocketClient olderWsClient;
            try (MockedConstruction<StudioWebSocketClient> clients =
                    mockConstruction(
                            StudioWebSocketClient.class,
                            (ws, context) -> when(ws.connect()).thenReturn(connection.asMono()))) {
                olderInit = older.initialization().toFuture();
                olderWsClient = clients.constructed().get(0);
            }
            CompletableFuture<Void> newerInit = newer.initialize();
            StudioClient newerClient = StudioManager.getClient();
            String newerRunId = StudioManager.getConfig().getRunId();
            newer.acknowledgeConnection();
            newerInit.get(5, TimeUnit.SECONDS);
            Tracer newerTracer = TracerRegistry.get();
            TestAgent agent = new TestAgent();

            connection.tryEmitError(new RuntimeException("WebSocket connection failed"));
            StepVerifier.create(Mono.fromFuture(olderInit))
                    .expectErrorMessage("WebSocket connection failed")
                    .verify(Duration.ofSeconds(5));

            assertSame(newerClient, StudioManager.getClient());
            assertSame(newerTracer, TracerRegistry.get());
            verify(olderWsClient, org.mockito.Mockito.atLeastOnce()).close();
            agent.call(postCallEvent().getFinalMessage()).block(Duration.ofSeconds(5));
            newer.assertMessageRunId(newerRunId);
        }
    }

    @Test
    void testOlderSuccessDoesNotReplaceCompletedNewerInitialization() throws Exception {
        try (LocalStudio older = new LocalStudio();
                LocalStudio newer = new LocalStudio()) {
            CompletableFuture<Void> olderInit = older.initialize();
            CompletableFuture<Void> newerInit = newer.initialize();
            StudioClient newerClient = StudioManager.getClient();
            String newerRunId = StudioManager.getConfig().getRunId();
            newer.acknowledgeConnection();
            newerInit.get(5, TimeUnit.SECONDS);
            Tracer newerTracer = TracerRegistry.get();
            TestAgent agent = new TestAgent();

            older.acknowledgeConnection();
            older.assertAborted(olderInit);

            assertSame(newerClient, StudioManager.getClient());
            assertSame(newerTracer, TracerRegistry.get());
            older.assertDisconnected();
            agent.call(postCallEvent().getFinalMessage()).block(Duration.ofSeconds(5));
            newer.assertMessageRunId(newerRunId);
            assertEquals(0, older.messages.size());
        }
    }

    @Test
    void testOlderCancellationDoesNotShutDownNewerInitialization() throws Exception {
        Sinks.One<Void> connection = Sinks.one();
        try (LocalStudio older = new LocalStudio();
                LocalStudio newer = new LocalStudio()) {
            CompletableFuture<Void> olderInit;
            StudioWebSocketClient olderWsClient;
            try (MockedConstruction<StudioWebSocketClient> clients =
                    mockConstruction(
                            StudioWebSocketClient.class,
                            (ws, context) -> when(ws.connect()).thenReturn(connection.asMono()))) {
                olderInit = older.initialization().toFuture();
                olderWsClient = clients.constructed().get(0);
            }
            CompletableFuture<Void> newerInit = newer.initialize();
            StudioClient newerClient = StudioManager.getClient();
            String newerRunId = StudioManager.getConfig().getRunId();
            newer.acknowledgeConnection();
            newerInit.get(5, TimeUnit.SECONDS);
            Tracer newerTracer = TracerRegistry.get();
            TestAgent agent = new TestAgent();

            assertTrue(olderInit.cancel(true));

            assertSame(newerClient, StudioManager.getClient());
            assertSame(newerTracer, TracerRegistry.get());
            verify(olderWsClient, org.mockito.Mockito.atLeastOnce()).close();
            agent.call(postCallEvent().getFinalMessage()).block(Duration.ofSeconds(5));
            newer.assertMessageRunId(newerRunId);
        }
    }

    @Test
    void testCurrentCancellationDeactivatesExistingAgentHook() throws Exception {
        try (LocalStudio first = new LocalStudio();
                LocalStudio pending = new LocalStudio()) {
            CompletableFuture<Void> firstInit = first.initialize();
            first.acknowledgeConnection();
            firstInit.get(5, TimeUnit.SECONDS);
            TestAgent agent = new TestAgent();
            CompletableFuture<Void> pendingInit = pending.initialize();

            assertTrue(pendingInit.cancel(true));
            pending.assertDisconnected();

            assertNull(StudioManager.getClient());
            assertNull(StudioManager.getConfig());
            assertEquals(0, countStudioHooks(systemHooks()));
            agent.call(postCallEvent().getFinalMessage()).block(Duration.ofSeconds(5));
            assertEquals(0, first.messages.size());
            assertEquals(0, pending.messages.size());
        }
    }

    @Test
    void testCancellationDoesNotInvokeErrorRecovery() throws Exception {
        AtomicInteger recoveryCalls = new AtomicInteger();
        try (LocalStudio pending = new LocalStudio()) {
            Disposable subscription =
                    pending.initialization()
                            .onErrorResume(
                                    e -> {
                                        recoveryCalls.incrementAndGet();
                                        return Mono.empty();
                                    })
                            .subscribe(v -> {}, e -> {});
            pending.capturePendingHandshake();

            subscription.dispose();

            pending.assertDisconnected();
            assertEquals(0, recoveryCalls.get());
            assertFalse(StudioManager.isInitialized());
            assertEquals(0, countStudioHooks(systemHooks()));
            assertEquals(0, pending.successContinuations.get());
        }
    }

    @Test
    void testShutdownAbortsPendingHandshakeBeforeTimeout() throws Exception {
        Tracer external = mock(Tracer.class, CALLS_REAL_METHODS);
        try (LocalStudio pending = new LocalStudio()) {
            TracerRegistry.register(external);
            CompletableFuture<Void> initialization = pending.initialize();

            StudioManager.shutdown();
            pending.assertPromptlyAborted(initialization);
            pending.assertDisconnected();
            pending.acknowledgeConnection();
            pending.deliverLateConnectionCallback();

            assertFalse(StudioManager.isInitialized());
            assertNull(StudioManager.getWebSocketClient());
            assertSame(external, TracerRegistry.get());
            verify(external, never()).shutdown();
            assertEquals(0, countStudioHooks(systemHooks()));
            assertEquals(0, pending.successContinuations.get());
        } finally {
            TracerRegistry.resetToNoop();
        }
    }

    @Test
    void testSupersessionAbortsPendingHandshakeBeforeTimeout() throws Exception {
        try (LocalStudio first = new LocalStudio();
                LocalStudio older = new LocalStudio();
                LocalStudio newer = new LocalStudio()) {
            CompletableFuture<Void> firstInit = first.initialize();
            first.acknowledgeConnection();
            firstInit.get(5, TimeUnit.SECONDS);
            String firstRunId = StudioManager.getConfig().getRunId();
            Tracer firstTracer = TracerRegistry.get();
            TestAgent agent = new TestAgent();
            CompletableFuture<Void> olderInit = older.initialize();
            CompletableFuture<Void> newerInit = newer.initialize();
            StudioClient newerClient = StudioManager.getClient();
            StudioWebSocketClient newerWsClient = StudioManager.getWebSocketClient();
            String newerRunId = StudioManager.getConfig().getRunId();

            older.assertPromptlyAborted(olderInit);
            older.assertDisconnected();
            older.acknowledgeConnection();
            older.deliverLateConnectionCallback();

            assertSame(newerClient, StudioManager.getClient());
            assertSame(newerWsClient, StudioManager.getWebSocketClient());
            assertFalse(newerInit.isDone());
            assertFalse(newerWsClient.isConnected());
            assertSame(firstTracer, TracerRegistry.get());
            agent.call(postCallEvent().getFinalMessage()).block(Duration.ofSeconds(5));
            first.assertMessageRunId(firstRunId);
            assertEquals(0, newer.messages.size());

            newer.acknowledgeConnection();
            newerInit.get(5, TimeUnit.SECONDS);
            Tracer newerTracer = TracerRegistry.get();
            older.deliverLateConnectionCallback();
            assertSame(newerClient, StudioManager.getClient());
            assertTrue(newerWsClient.isConnected());
            assertSame(newerTracer, TracerRegistry.get());
            assertEquals(0, older.successContinuations.get());
            assertEquals(1, newer.successContinuations.get());
            agent.call(postCallEvent().getFinalMessage()).block(Duration.ofSeconds(5));
            newer.assertMessageRunId(newerRunId);
        }
    }

    @Test
    void testShutdownDoesNotCleanUpInitializationStartedByErrorContinuation() throws Exception {
        Sinks.One<Void> connection = Sinks.one();
        try (LocalStudio pending = new LocalStudio();
                LocalStudio newer = new LocalStudio();
                MockedConstruction<StudioWebSocketClient> clients =
                        mockConstruction(
                                StudioWebSocketClient.class,
                                (ws, context) -> {
                                    if (context.getCount() == 1) {
                                        when(ws.connect()).thenReturn(connection.asMono());
                                        doAnswer(
                                                        invocation -> {
                                                            connection.tryEmitError(
                                                                    new IllegalStateException(
                                                                            "Studio WebSocket"
                                                                                    + " client is"
                                                                                    + " closed"));
                                                            return null;
                                                        })
                                                .when(ws)
                                                .close();
                                    } else {
                                        when(ws.connect()).thenReturn(Mono.empty());
                                    }
                                })) {
            CompletableFuture<Void> initialization =
                    pending.initialization()
                            .onErrorResume(IllegalStateException.class, e -> newer.initialization())
                            .toFuture();

            StudioManager.shutdown();
            initialization.get(5, TimeUnit.SECONDS);

            assertEquals(2, clients.constructed().size());
            assertSame(clients.constructed().get(1), StudioManager.getWebSocketClient());
            verify(clients.constructed().get(1), never()).close();
            assertTrue(StudioManager.isInitialized());
            assertFalse(TracerRegistry.get() instanceof NoopTracer);
            assertEquals(0, pending.successContinuations.get());
            assertEquals(1, newer.successContinuations.get());
            new TestAgent().call(postCallEvent().getFinalMessage()).block(Duration.ofSeconds(5));
            newer.assertMessageRunId(StudioManager.getConfig().getRunId());
        }
    }

    @Test
    void testInitializationCompletionAfterShutdownDoesNotRestoreHook() throws Exception {
        Sinks.One<Void> connection = Sinks.one();
        try (LocalStudio studio = new LocalStudio();
                MockedConstruction<StudioWebSocketClient> clients =
                        mockConstruction(
                                StudioWebSocketClient.class,
                                (ws, context) ->
                                        when(ws.connect()).thenReturn(connection.asMono()))) {
            CompletableFuture<Void> initialization = studio.initialization().toFuture();
            StudioManager.shutdown();
            connection.tryEmitEmpty();
            studio.assertAborted(initialization);
            verify(clients.constructed().get(0), org.mockito.Mockito.atLeastOnce()).close();

            assertFalse(StudioManager.isInitialized());
            assertNull(StudioManager.getWebSocketClient());
            assertNull(StudioManager.getClient());
            assertEquals(0, countStudioHooks(systemHooks()));
            new TestAgent().call(postCallEvent().getFinalMessage()).block(Duration.ofSeconds(5));
            assertEquals(0, studio.messages.size());
        }
    }

    @Test
    void testHttpRegistrationCompletionAfterShutdownDoesNotConnect() throws Exception {
        try (LocalStudio studio = new LocalStudio(true)) {
            CompletableFuture<Void> initialization = studio.initializeWithPendingRegistration();
            StudioManager.shutdown();

            studio.acknowledgeConnection();
            studio.releaseRegistration.countDown();
            studio.assertAborted(initialization);

            assertEquals(0, studio.socketRequests.get());
            assertFalse(StudioManager.isInitialized());
            assertNull(StudioManager.getWebSocketClient());
            assertNull(StudioManager.getClient());
            assertEquals(0, countStudioHooks(systemHooks()));
        }
    }

    @Test
    void testSupersededHttpRegistrationDoesNotConnect() throws Exception {
        try (LocalStudio older = new LocalStudio(true);
                LocalStudio newer = new LocalStudio()) {
            CompletableFuture<Void> olderInit = older.initializeWithPendingRegistration();
            CompletableFuture<Void> newerInit = newer.initialize();
            StudioClient newerClient = StudioManager.getClient();
            StudioWebSocketClient newerWsClient = StudioManager.getWebSocketClient();
            String newerRunId = StudioManager.getConfig().getRunId();
            newer.acknowledgeConnection();
            newerInit.get(5, TimeUnit.SECONDS);
            Tracer newerTracer = TracerRegistry.get();
            TestAgent agent = new TestAgent();

            older.acknowledgeConnection();
            older.releaseRegistration.countDown();
            older.assertAborted(olderInit);

            assertEquals(0, older.socketRequests.get());
            assertSame(newerClient, StudioManager.getClient());
            assertSame(newerWsClient, StudioManager.getWebSocketClient());
            assertTrue(newerWsClient.isConnected());
            assertSame(newerTracer, TracerRegistry.get());
            assertEquals(1, newer.successContinuations.get());
            agent.call(postCallEvent().getFinalMessage()).block(Duration.ofSeconds(5));
            newer.assertMessageRunId(newerRunId);
        }
    }

    @Test
    void testCancellationBeforeActivationPreservesExternalTracer() throws Exception {
        Tracer external = mock(Tracer.class, CALLS_REAL_METHODS);
        try (LocalStudio pending = new LocalStudio()) {
            TracerRegistry.register(external);
            CompletableFuture<Void> initialization = pending.initialize();

            assertTrue(initialization.cancel(true));
            pending.assertDisconnected();

            assertSame(external, TracerRegistry.get());
            verify(external, never()).shutdown();
        } finally {
            TracerRegistry.resetToNoop();
        }
    }

    @Test
    void testFailureBeforeActivationPreservesExternalTracer() throws Exception {
        Tracer external = mock(Tracer.class, CALLS_REAL_METHODS);
        try (LocalStudio pending = new LocalStudio()) {
            TracerRegistry.register(external);
            CompletableFuture<Void> initialization = pending.initialize();

            pending.rejectConnection();
            StepVerifier.create(Mono.fromFuture(initialization))
                    .expectErrorMessage("WebSocket connection failed")
                    .verify(Duration.ofSeconds(5));
            pending.assertDisconnected();

            assertSame(external, TracerRegistry.get());
            verify(external, never()).shutdown();
        } finally {
            TracerRegistry.resetToNoop();
        }
    }

    @Test
    void testTracingHeadersOnlyReachOtlpCollector() throws Exception {
        try (LocalStudio studio = new LocalStudio();
                MockWebServer collector = new MockWebServer()) {
            collector.start();
            collector.enqueue(new MockResponse().setResponseCode(200));
            studio.acknowledgeConnection();
            StudioManager.init()
                    .studioUrl(studio.server.url("").toString().replaceAll("/$", ""))
                    .tracingUrl(collector.url("/otel/v1/traces").toString())
                    .tracingHeaders(
                            Map.of("Authorization", "Bearer test-token", "X-Tenant", "demo"))
                    .initialize()
                    .block(Duration.ofSeconds(5));

            new TestAgent().call(postCallEvent().getFinalMessage()).block(Duration.ofSeconds(5));
            studio.assertMessageRunId(StudioManager.getConfig().getRunId());
            StudioManager.shutdown(); // Flush the batch span processor before inspecting requests.

            RecordedRequest trace = collector.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(trace);
            assertEquals("POST", trace.getMethod());
            assertEquals("/otel/v1/traces", trace.getPath());
            assertEquals("Bearer test-token", trace.getHeader("Authorization"));
            assertEquals("demo", trace.getHeader("X-Tenant"));
            for (int i = studio.server.getRequestCount(); i > 0; i--) {
                RecordedRequest request = studio.server.takeRequest(5, TimeUnit.SECONDS);
                assertNotNull(request);
                assertNull(request.getHeader("Authorization"), request.getPath());
                assertNull(request.getHeader("X-Tenant"), request.getPath());
            }
        }
    }

    @Test
    void testShutdownResetsOwnedTracer() throws Exception {
        try (LocalStudio studio = new LocalStudio()) {
            CompletableFuture<Void> initialization = studio.initialize();
            studio.acknowledgeConnection();
            initialization.get(5, TimeUnit.SECONDS);
            assertFalse(TracerRegistry.get() instanceof NoopTracer);

            StudioManager.shutdown();
            studio.assertDisconnected();

            assertInstanceOf(NoopTracer.class, TracerRegistry.get());
            assertFalse(StudioManager.isInitialized());
            assertEquals(0, countStudioHooks(systemHooks()));
        }
    }

    @Test
    void testShutdownPreservesExternalReplacementTracer() throws Exception {
        Tracer external = mock(Tracer.class, CALLS_REAL_METHODS);
        try (LocalStudio studio = new LocalStudio()) {
            CompletableFuture<Void> initialization = studio.initialize();
            studio.acknowledgeConnection();
            initialization.get(5, TimeUnit.SECONDS);
            TracerRegistry.register(external);

            StudioManager.shutdown();

            assertSame(external, TracerRegistry.get());
            verify(external, never()).shutdown();
        } finally {
            TracerRegistry.resetToNoop();
        }
    }

    @Test
    void testConnectionTimeoutReleasesPendingSocket() throws Exception {
        try (LocalStudio pending = new LocalStudio()) {
            CompletableFuture<Void> initialization = pending.initialize();

            StepVerifier.create(Mono.fromFuture(initialization))
                    .expectError(java.util.concurrent.TimeoutException.class)
                    .verify(Duration.ofSeconds(15));

            pending.assertDisconnected();
            assertNull(StudioManager.getClient());
            assertEquals(0, countStudioHooks(systemHooks()));
        }
    }

    private static final class LocalStudio implements AutoCloseable {
        private final MockWebServer server = new MockWebServer();
        private final CountDownLatch registrationRequested = new CountDownLatch(1);
        private final CountDownLatch releaseRegistration = new CountDownLatch(1);
        private final AtomicInteger socketRequests = new AtomicInteger();
        private final AtomicInteger successContinuations = new AtomicInteger();
        private final CountDownLatch connectionRequested = new CountDownLatch(1);
        private final CountDownLatch connectionClosed = new CountDownLatch(1);
        private final BlockingQueue<String> packets = new LinkedBlockingQueue<>();
        private final BlockingQueue<String> messages = new LinkedBlockingQueue<>();
        private StudioClient client;
        private StudioWebSocketClient wsClient;
        private List<Emitter.Listener> connectionCallbacks;
        private volatile boolean closed;

        LocalStudio() throws Exception {
            this(false);
        }

        LocalStudio(boolean holdRegistration) throws Exception {
            server.setDispatcher(
                    new Dispatcher() {
                        @Override
                        public MockResponse dispatch(RecordedRequest request)
                                throws InterruptedException {
                            String path = request.getRequestUrl().encodedPath();
                            if (path.equals("/trpc/registerRun")) {
                                registrationRequested.countDown();
                                if (holdRegistration
                                        && !releaseRegistration.await(5, TimeUnit.SECONDS)) {
                                    return new MockResponse().setResponseCode(504);
                                }
                                return new MockResponse().setBody("{}");
                            }
                            if (path.equals("/v1/traces")) {
                                return new MockResponse().setBody("{}");
                            }
                            if (path.equals("/trpc/pushMessage")) {
                                messages.add(request.getBody().readUtf8());
                                return new MockResponse().setBody("{}");
                            }
                            if (!path.equals("/socket.io/")) {
                                return new MockResponse().setResponseCode(404);
                            }
                            socketRequests.incrementAndGet();
                            if ("POST".equals(request.getMethod())) {
                                String packet = request.getBody().readUtf8();
                                if (packet.startsWith("40/python,")) {
                                    connectionRequested.countDown();
                                }
                                return new MockResponse().setBody("ok");
                            }
                            if (request.getRequestUrl().queryParameter("sid") == null) {
                                return new MockResponse()
                                        .setBody(
                                                "0{\"sid\":\"test-session\",\"upgrades\":[],"
                                                        + "\"pingInterval\":25000,"
                                                        + "\"pingTimeout\":20000}");
                            }
                            if (closed) {
                                return new MockResponse().setBody("1");
                            }
                            String packet = packets.poll(5, TimeUnit.SECONDS);
                            return new MockResponse().setBody(packet == null ? "2" : packet);
                        }
                    });
            server.start();
        }

        Mono<Void> initialization() {
            return StudioManager.init()
                    .studioUrl(server.url("").toString().replaceAll("/$", ""))
                    .tracingUrl(server.url("/v1/traces").toString())
                    .project("test")
                    .runName("test")
                    .maxRetries(0)
                    .reconnectAttempts(0)
                    .initialize()
                    .then(Mono.fromRunnable(successContinuations::incrementAndGet));
        }

        CompletableFuture<Void> initializeWithPendingRegistration() throws Exception {
            CompletableFuture<Void> result =
                    initialization().subscribeOn(Schedulers.boundedElastic()).toFuture();
            assertTrue(registrationRequested.await(5, TimeUnit.SECONDS));
            client = StudioManager.getClient();
            wsClient = StudioManager.getWebSocketClient();
            return result;
        }

        CompletableFuture<Void> initialize() throws Exception {
            CompletableFuture<Void> result = initialization().toFuture();
            capturePendingHandshake();
            return result;
        }

        void capturePendingHandshake() throws Exception {
            assertTrue(
                    connectionRequested.await(5, TimeUnit.SECONDS),
                    "Socket.IO namespace connection was not requested");
            client = StudioManager.getClient();
            wsClient = StudioManager.getWebSocketClient();
            Field socketField = StudioWebSocketClient.class.getDeclaredField("socket");
            socketField.setAccessible(true);
            Socket socket = (Socket) socketField.get(wsClient);
            connectionCallbacks = List.copyOf(socket.listeners(Socket.EVENT_CONNECT));
            Field engineField = Manager.class.getDeclaredField("engine");
            engineField.setAccessible(true);
            io.socket.engineio.client.Socket engine =
                    (io.socket.engineio.client.Socket) engineField.get(socket.io());
            engine.once(
                    io.socket.engineio.client.Socket.EVENT_CLOSE,
                    args -> connectionClosed.countDown());
        }

        void assertAborted(CompletableFuture<Void> initialization) {
            StepVerifier.create(Mono.fromFuture(initialization))
                    .expectErrorMatches(
                            error ->
                                    error instanceof IllegalStateException
                                            && "Studio initialization was aborted"
                                                    .equals(error.getMessage()))
                    .verify(Duration.ofSeconds(5));
            assertEquals(0, successContinuations.get());
        }

        void assertPromptlyAborted(CompletableFuture<Void> initialization) {
            StepVerifier.create(Mono.fromFuture(initialization))
                    .expectErrorMatches(
                            error ->
                                    error instanceof IllegalStateException
                                            && "Studio initialization was aborted"
                                                    .equals(error.getMessage()))
                    .verify(Duration.ofSeconds(2));
            assertEquals(0, successContinuations.get());
        }

        void deliverLateConnectionCallback() {
            connectionCallbacks.forEach(callback -> callback.call());
        }

        void assertDisconnected() throws Exception {
            assertTrue(
                    connectionClosed.await(5, TimeUnit.SECONDS),
                    "Socket.IO connection was not closed");
            assertFalse(wsClient.isConnected());
        }

        void acknowledgeConnection() {
            packets.add("40/python,{\"sid\":\"test-namespace\"}");
        }

        void rejectConnection() {
            packets.add("44/python,{\"message\":\"connection rejected\"}");
        }

        void assertMessageRunId(String runId) throws Exception {
            String message = messages.poll(2, TimeUnit.SECONDS);
            assertNotNull(message, "Agent did not forward its message to the expected Studio");
            assertEquals(runId, JsonUtils.getJsonCodec().fromJson(message, Map.class).get("runId"));
        }

        @Override
        public void close() throws Exception {
            releaseRegistration.countDown();
            StudioManager.shutdown();
            closed = true;
            packets.offer("1");
            if (wsClient != null) {
                wsClient.close();
            }
            if (client != null) {
                client.shutdown();
            }
            server.shutdown();
        }
    }

    private static StudioMessageHook singleStudioHook() throws Exception {
        return systemHooks().stream()
                .filter(StudioMessageHook.class::isInstance)
                .map(StudioMessageHook.class::cast)
                .findFirst()
                .orElseThrow();
    }

    private static StudioMessageHook studioHookOf(AgentBase agent) {
        return agent.getHooks().stream()
                .filter(StudioMessageHook.class::isInstance)
                .map(StudioMessageHook.class::cast)
                .findFirst()
                .orElseThrow();
    }

    private static PostCallEvent postCallEvent() {
        Msg msg =
                Msg.builder()
                        .name("agent")
                        .role(MsgRole.ASSISTANT)
                        .content(TextBlock.builder().text("hello").build())
                        .build();
        return new PostCallEvent(mock(Agent.class), msg);
    }

    private static final class TestAgent extends AgentBase {
        TestAgent() {
            super("studio-test-agent", "test", List.of());
        }

        @Override
        protected Mono<Msg> doCall(List<Msg> msgs) {
            return Mono.just(msgs.get(0));
        }

        @Override
        protected Mono<Msg> handleInterrupt(InterruptContext context, Msg... originalArgs) {
            return Mono.empty();
        }
    }

    private static long countStudioHooks(List<Hook> hooks) {
        return hooks.stream().filter(StudioMessageHook.class::isInstance).count();
    }

    private static void setClient(StudioClient client) throws Exception {
        Field field = StudioManager.class.getDeclaredField("client");
        field.setAccessible(true);
        field.set(null, client);
    }

    @SuppressWarnings("unchecked")
    private static List<Hook> systemHooks() throws Exception {
        Field field = AgentBase.class.getDeclaredField("systemHooks");
        field.setAccessible(true);
        return (List<Hook>) field.get(null);
    }
}
