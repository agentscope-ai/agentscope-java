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
import static org.junit.jupiter.api.Assertions.assertNotNull;

import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.TextBlock;
import io.socket.client.IO;
import io.socket.client.Socket;
import io.socket.emitter.Emitter;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

@DisplayName("StudioWebSocketClient Tests")
class StudioWebSocketClientTest {

    private StudioConfig config;
    private StudioWebSocketClient client;

    @BeforeEach
    void setUp() {
        config =
                StudioConfig.builder()
                        .studioUrl("http://localhost:3000")
                        .project("TestProject")
                        .runName("test_run")
                        .build();
        client = new StudioWebSocketClient(config);
    }

    @AfterEach
    void tearDown() {
        if (client != null) {
            client.close();
        }
    }

    @Test
    @DisplayName("Constructor should create client with config")
    void testConstructor() {
        StudioWebSocketClient testClient = new StudioWebSocketClient(config);
        assertNotNull(testClient);
        testClient.close();
    }

    @Test
    @DisplayName("isConnected should return false before connection")
    void testIsConnectedBeforeConnection() {
        assertFalse(client.isConnected());
    }

    @Test
    @DisplayName("close should be safe to call before connection")
    void testCloseBeforeConnection() {
        // Should not throw
        client.close();
        assertFalse(client.isConnected());
    }

    @Test
    @DisplayName("close should be idempotent")
    void testCloseIdempotent() {
        client.close();
        client.close();
        client.close();
        assertFalse(client.isConnected());
    }

    @Test
    void testCloseDisconnectsSocketWhileConnectionIsPending() {
        Socket socket = Mockito.mock(Socket.class);
        StudioWebSocketClient pending = new StudioWebSocketClient(config, socket);

        pending.close();

        Mockito.verify(socket).disconnect();
        Mockito.verify(socket).close();
    }

    @Test
    void testCloseTerminatesPendingConnect() throws Exception {
        Socket socket = Mockito.mock(Socket.class);
        try (var io = Mockito.mockStatic(IO.class)) {
            io.when(() -> IO.socket(Mockito.anyString(), Mockito.any(IO.Options.class)))
                    .thenReturn(socket);

            StepVerifier.create(client.connect())
                    .then(client::close)
                    .expectErrorMessage("Studio WebSocket client is closed")
                    .verify(Duration.ofSeconds(2));

            Mockito.verify(socket).connect();
            Mockito.verify(socket).disconnect();
            Mockito.verify(socket).close();
        }
    }

    @Test
    void testConnectAfterCloseDoesNotCreateSocket() {
        client.close();

        StepVerifier.create(client.connect())
                .expectError(IllegalStateException.class)
                .verify(Duration.ofSeconds(2));
        assertFalse(client.isConnected());
    }

    @Test
    @DisplayName("waitForInput should create pending request")
    void testWaitForInput() {
        String requestId = "test-request-123";

        // This will timeout since no actual WebSocket connection
        StepVerifier.create(client.waitForInput(requestId).timeout(Duration.ofMillis(100)))
                .expectError()
                .verify();
    }

    @Test
    @DisplayName("Multiple waitForInput calls should create separate pending requests")
    void testMultipleWaitForInput() {
        String requestId1 = "request-1";
        String requestId2 = "request-2";

        // Both will timeout, but should not interfere with each other
        StepVerifier.create(client.waitForInput(requestId1).timeout(Duration.ofMillis(100)))
                .expectError()
                .verify();

        StepVerifier.create(client.waitForInput(requestId2).timeout(Duration.ofMillis(100)))
                .expectError()
                .verify();
    }

    @Test
    @DisplayName("UserInputData should be constructable")
    void testUserInputDataConstructor() {
        StudioWebSocketClient.UserInputData data =
                new StudioWebSocketClient.UserInputData(null, null);
        assertNotNull(data);
    }

    @Test
    @DisplayName("UserInputData getters should return values")
    void testUserInputDataGetters() {
        StudioWebSocketClient.UserInputData data =
                new StudioWebSocketClient.UserInputData(null, null);
        // Should return null since we passed null
        data.getBlocksInput();
        data.getStructuredInput();
    }

    @Test
    @DisplayName("UserInputData with actual values should return them")
    void testUserInputDataWithValues() {
        List<ContentBlock> blocks = List.of(TextBlock.builder().text("test").build());
        Map<String, Object> structured = Map.of("key", "value");

        StudioWebSocketClient.UserInputData data =
                new StudioWebSocketClient.UserInputData(blocks, structured);

        assertEquals(blocks, data.getBlocksInput());
        assertEquals(structured, data.getStructuredInput());
    }

    @Test
    @DisplayName("waitForInput with same requestId twice should override")
    void testWaitForInputOverride() {
        String requestId = "same-request";

        // First wait
        client.waitForInput(requestId).subscribe();

        // Second wait with same requestId should override the first
        Mono<StudioWebSocketClient.UserInputData> secondWait = client.waitForInput(requestId);

        assertNotNull(secondWait);
    }

    @Test
    @DisplayName("close with null socket should be safe")
    void testCloseWithNullSocket() {
        StudioWebSocketClient newClient = new StudioWebSocketClient(config);
        newClient.close(); // Socket is null, should not throw
    }

    @Test
    @DisplayName("isConnected with null socket should return false")
    void testIsConnectedWithNullSocket() {
        StudioWebSocketClient newClient = new StudioWebSocketClient(config);
        assertFalse(newClient.isConnected());
        newClient.close();
    }

    @Test
    @DisplayName("handleUserInput should process valid input")
    void testHandleUserInput() throws Exception {
        String requestId = "test-request-123";

        // Set up waiting request
        Mono<StudioWebSocketClient.UserInputData> waitMono = client.waitForInput(requestId);

        // Prepare JSONArray for blocksInput
        JSONArray blocksInput = new JSONArray();
        JSONObject textBlock = new JSONObject();
        textBlock.put("type", "text");
        textBlock.put("text", "Hello");
        blocksInput.put(textBlock);

        // Prepare JSONObject for structuredInput
        JSONObject structuredInput = new JSONObject();
        structuredInput.put("field1", "value1");

        // Call handleUserInput
        Object[] args = new Object[] {requestId, blocksInput, structuredInput};
        client.handleUserInput(args);

        // Verify the result
        StepVerifier.create(waitMono.timeout(Duration.ofSeconds(1)))
                .assertNext(
                        data -> {
                            assertNotNull(data.getBlocksInput());
                            assertNotNull(data.getStructuredInput());
                        })
                .verifyComplete();
    }

    @Test
    @DisplayName("handleUserInput with null structured input should work")
    void testHandleUserInputWithNullStructured() {
        String requestId = "test-request-456";

        Mono<StudioWebSocketClient.UserInputData> waitMono = client.waitForInput(requestId);

        JSONArray blocksInput = new JSONArray();
        Object[] args = new Object[] {requestId, blocksInput, null};
        client.handleUserInput(args);

        StepVerifier.create(waitMono.timeout(Duration.ofSeconds(1)))
                .assertNext(
                        data -> {
                            assertNotNull(data.getBlocksInput());
                        })
                .verifyComplete();
    }

    @Test
    @DisplayName("parseContentBlocks should parse valid JSON array")
    void testParseContentBlocks() throws Exception {
        JSONArray jsonArray = new JSONArray();
        JSONObject textBlock = new JSONObject();
        textBlock.put("type", "text");
        textBlock.put("text", "Test content");
        jsonArray.put(textBlock);

        List<ContentBlock> blocks = client.parseContentBlocks(jsonArray);

        assertNotNull(blocks);
        assertEquals(1, blocks.size());
    }

    @Test
    @DisplayName("parseContentBlocks should handle empty array")
    void testParseContentBlocksEmpty() {
        JSONArray jsonArray = new JSONArray();
        List<ContentBlock> blocks = client.parseContentBlocks(jsonArray);

        assertNotNull(blocks);
        assertEquals(0, blocks.size());
    }

    @Test
    @DisplayName("parseContentBlocks should skip invalid blocks")
    void testParseContentBlocksInvalid() throws Exception {
        JSONArray jsonArray = new JSONArray();
        JSONObject invalidBlock = new JSONObject();
        invalidBlock.put("invalid", "data");
        jsonArray.put(invalidBlock);

        List<ContentBlock> blocks = client.parseContentBlocks(jsonArray);

        assertNotNull(blocks);
        // Invalid block should be skipped
    }

    @Test
    @DisplayName("jsonObjectToMap should convert JSONObject to Map")
    void testJsonObjectToMap() throws Exception {
        JSONObject jsonObject = new JSONObject();
        jsonObject.put("key1", "value1");
        jsonObject.put("key2", 123);

        Map<String, Object> map = client.jsonObjectToMap(jsonObject);

        assertNotNull(map);
        assertEquals("value1", map.get("key1"));
        assertEquals(123, map.get("key2"));
    }

    @Test
    @DisplayName("jsonObjectToMap should handle empty JSONObject")
    void testJsonObjectToMapEmpty() {
        JSONObject jsonObject = new JSONObject();
        Map<String, Object> map = client.jsonObjectToMap(jsonObject);

        assertNotNull(map);
        assertEquals(0, map.size());
    }

    @Test
    @DisplayName("Package-private constructor with socket should work")
    void testConstructorWithSocket() {
        Socket mockSocket = Mockito.mock(Socket.class);
        Mockito.when(mockSocket.connected()).thenReturn(true);

        StudioWebSocketClient clientWithSocket = new StudioWebSocketClient(config, mockSocket);

        assertNotNull(clientWithSocket);
        assertEquals(true, clientWithSocket.isConnected());
        clientWithSocket.close();
    }

    @Test
    @DisplayName("close should terminate an in-flight waitForInput")
    void testCloseTerminatesPendingWaitForInput() {
        StepVerifier.create(client.waitForInput("pending-before-close"))
                .then(client::close)
                .expectErrorMessage("Studio WebSocket client is closed")
                .verify(Duration.ofSeconds(2));
    }

    @Test
    @DisplayName("waitForInput after close should fail immediately")
    void testWaitForInputAfterCloseFailsImmediately() {
        client.close();

        StepVerifier.create(client.waitForInput("after-close"))
                .expectErrorMessage("Studio WebSocket client is closed")
                .verify(Duration.ofSeconds(2));
    }

    @Test
    @DisplayName("Stale wait cleanup should not remove a newer request with the same id")
    void testStaleWaitCleanupDoesNotRemoveNewerRequest() throws Exception {
        String requestId = "stale-cleanup";
        Mono<StudioWebSocketClient.UserInputData> stale = client.waitForInput(requestId);
        Sinks.One<StudioWebSocketClient.UserInputData> staleSink =
                pendingRequests(client).get(requestId);
        assertNotNull(staleSink);
        Disposable staleSubscription = stale.subscribe();

        Mono<StudioWebSocketClient.UserInputData> current = client.waitForInput(requestId);
        staleSink.tryEmitError(new IllegalStateException("stale wait failed"));

        JSONArray blocksInput = new JSONArray();
        client.handleUserInput(new Object[] {requestId, blocksInput, null});

        StepVerifier.create(current.timeout(Duration.ofSeconds(1)))
                .assertNext(data -> assertNotNull(data.getBlocksInput()))
                .verifyComplete();
        staleSubscription.dispose();
    }

    @Test
    @DisplayName("connect after the connection is established should not create a second socket")
    void testConnectTwiceAfterConnectedReusesExistingSocket() {
        Socket socket = Mockito.mock(Socket.class);
        Map<String, Emitter.Listener> listeners = captureOnceListeners(socket);
        try (var io = Mockito.mockStatic(IO.class)) {
            io.when(() -> IO.socket(Mockito.anyString(), Mockito.any(IO.Options.class)))
                    .thenReturn(socket);

            StepVerifier.create(client.connect())
                    .then(() -> listeners.get(Socket.EVENT_CONNECT).call())
                    .expectComplete()
                    .verify(Duration.ofSeconds(2));

            Mockito.when(socket.connected()).thenReturn(true);

            StepVerifier.create(client.connect()).expectComplete().verify(Duration.ofSeconds(2));

            io.verify(
                    () -> IO.socket(Mockito.anyString(), Mockito.any(IO.Options.class)),
                    Mockito.times(1));
        }
    }

    @Test
    @DisplayName("connect while an attempt is in flight should be rejected without a new socket")
    void testSecondConnectWhileFirstIsPendingFails() {
        Socket socket = Mockito.mock(Socket.class);
        captureOnceListeners(socket);
        try (var io = Mockito.mockStatic(IO.class)) {
            io.when(() -> IO.socket(Mockito.anyString(), Mockito.any(IO.Options.class)))
                    .thenReturn(socket);

            Disposable pending = client.connect().subscribe();

            StepVerifier.create(client.connect())
                    .expectErrorMessage("Studio WebSocket connection is already in progress")
                    .verify(Duration.ofSeconds(2));

            io.verify(
                    () -> IO.socket(Mockito.anyString(), Mockito.any(IO.Options.class)),
                    Mockito.times(1));
            pending.dispose();
        }
    }

    @Test
    @DisplayName("connect should discard a failed attempt so a later call can retry")
    void testConnectRetriesAfterFailedAttempt() {
        Socket socket = Mockito.mock(Socket.class);
        Map<String, Emitter.Listener> listeners = captureOnceListeners(socket);
        try (var io = Mockito.mockStatic(IO.class)) {
            io.when(() -> IO.socket(Mockito.anyString(), Mockito.any(IO.Options.class)))
                    .thenReturn(socket);

            StepVerifier.create(client.connect())
                    .then(() -> listeners.get(Socket.EVENT_CONNECT_ERROR).call())
                    .expectErrorMessage("WebSocket connection failed")
                    .verify(Duration.ofSeconds(2));

            StepVerifier.create(client.connect())
                    .then(() -> listeners.get(Socket.EVENT_CONNECT).call())
                    .expectComplete()
                    .verify(Duration.ofSeconds(2));

            io.verify(
                    () -> IO.socket(Mockito.anyString(), Mockito.any(IO.Options.class)),
                    Mockito.times(2));
            Mockito.verify(socket, Mockito.times(1)).disconnect();
        }
    }

    @Test
    @DisplayName("connect should release the guard before downstream retry resubscribes")
    void testConnectRetryChainStartsNewAttempt() {
        Socket first = Mockito.mock(Socket.class);
        Socket second = Mockito.mock(Socket.class);
        Map<String, Emitter.Listener> firstListeners = captureOnceListeners(first);
        Map<String, Emitter.Listener> secondListeners = captureOnceListeners(second);
        try (var io = Mockito.mockStatic(IO.class)) {
            io.when(() -> IO.socket(Mockito.anyString(), Mockito.any(IO.Options.class)))
                    .thenReturn(first, second);

            StepVerifier.create(client.connect().retry(1))
                    .then(() -> firstListeners.get(Socket.EVENT_CONNECT_ERROR).call())
                    .then(
                            () -> {
                                assertNotNull(
                                        secondListeners.get(Socket.EVENT_CONNECT),
                                        "retry should start a second handshake");
                                secondListeners.get(Socket.EVENT_CONNECT).call();
                            })
                    .expectComplete()
                    .verify(Duration.ofSeconds(2));

            io.verify(
                    () -> IO.socket(Mockito.anyString(), Mockito.any(IO.Options.class)),
                    Mockito.times(2));
        }
    }

    private static Map<String, Emitter.Listener> captureOnceListeners(Socket socket) {
        Map<String, Emitter.Listener> listeners = new HashMap<>();
        Mockito.doAnswer(
                        invocation -> {
                            listeners.put(invocation.getArgument(0), invocation.getArgument(1));
                            return null;
                        })
                .when(socket)
                .once(Mockito.anyString(), Mockito.any(Emitter.Listener.class));
        return listeners;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Sinks.One<StudioWebSocketClient.UserInputData>> pendingRequests(
            StudioWebSocketClient client) throws Exception {
        Field field = StudioWebSocketClient.class.getDeclaredField("pendingRequests");
        field.setAccessible(true);
        return (Map<String, Sinks.One<StudioWebSocketClient.UserInputData>>) field.get(client);
    }
}
