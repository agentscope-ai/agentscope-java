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
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.util.JsonUtils;
import java.io.IOException;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;

@Isolated("Changes the JVM default locale")
@DisplayName("StudioClient Tests")
class StudioClientTest {

    private MockWebServer mockServer;
    private StudioClient client;
    private StudioConfig config;

    @BeforeEach
    void setUp() throws IOException {
        mockServer = new MockWebServer();
        mockServer.start();

        String baseUrl = mockServer.url("/").toString();
        // Remove trailing slash
        if (baseUrl.endsWith("/")) {
            baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
        }

        config =
                StudioConfig.builder()
                        .studioUrl(baseUrl)
                        .project("TestProject")
                        .runName("test_run")
                        .runId("test-run-123")
                        .maxRetries(0) // Disable retries for faster tests
                        .build();

        client = new StudioClient(config);
    }

    @AfterEach
    void tearDown() throws IOException {
        if (client != null) {
            client.shutdown();
        }
        if (mockServer != null) {
            mockServer.shutdown();
        }
    }

    @Test
    @DisplayName("registerRun should send POST request with correct payload")
    void testRegisterRunSuccess() throws Exception {
        mockServer.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        Mono<Void> result = client.registerRun();

        StepVerifier.create(result).verifyComplete();

        // Verify request
        RecordedRequest request = mockServer.takeRequest();
        assertNotNull(request);
        assertEquals("/trpc/registerRun", request.getPath());
        assertEquals("POST", request.getMethod());
        assertTrue(request.getBody().size() > 0, "Request body should not be empty");
    }

    @Test
    @DisplayName("registerRun should retry on failure when retries are enabled")
    void testRegisterRunWithRetries() {
        // Create client with retries enabled
        StudioConfig configWithRetries =
                StudioConfig.builder()
                        .studioUrl(mockServer.url("/").toString().replaceAll("/$", ""))
                        .project("TestProject")
                        .runName("test_run")
                        .maxRetries(2)
                        .build();

        StudioClient retryClient = new StudioClient(configWithRetries);

        // First two requests fail, third succeeds
        mockServer.enqueue(new MockResponse().setResponseCode(500));
        mockServer.enqueue(new MockResponse().setResponseCode(500));
        mockServer.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        Mono<Void> result = retryClient.registerRun();

        StepVerifier.create(result).verifyComplete();

        retryClient.shutdown();
    }

    @Test
    @DisplayName("pushMessage should send the assistant wire role under a Turkish default locale")
    void testPushMessageSuccess() throws Exception {
        mockServer.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        Msg msg =
                Msg.builder()
                        .name("TestAgent")
                        .role(MsgRole.ASSISTANT)
                        .content(TextBlock.builder().text("Hello Studio!").build())
                        .build();

        Locale original = Locale.getDefault();
        Locale originalDisplay = Locale.getDefault(Locale.Category.DISPLAY);
        Locale originalFormat = Locale.getDefault(Locale.Category.FORMAT);
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            StepVerifier.create(client.pushMessage(msg)).verifyComplete();
        } finally {
            Locale.setDefault(original);
            Locale.setDefault(Locale.Category.DISPLAY, originalDisplay);
            Locale.setDefault(Locale.Category.FORMAT, originalFormat);
        }

        RecordedRequest request = mockServer.takeRequest();
        assertNotNull(request);
        assertEquals("/trpc/pushMessage", request.getPath());
        Map<?, ?> payload =
                JsonUtils.getJsonCodec().fromJson(request.getBody().readUtf8(), Map.class);
        assertEquals("assistant", payload.get("role"));
    }

    @Test
    @DisplayName("pushMessage should fail when server returns error")
    void testPushMessageFailure() {
        mockServer.enqueue(new MockResponse().setResponseCode(500));

        Msg msg =
                Msg.builder()
                        .name("TestAgent")
                        .role(MsgRole.ASSISTANT)
                        .content(TextBlock.builder().text("Hello Studio!").build())
                        .build();

        Mono<Void> result = client.pushMessage(msg);

        // With retries disabled, expect RetryExhaustedException wrapping IOException
        StepVerifier.create(result).expectError().verify();
    }

    @Test
    @DisplayName("requestUserInput should send request and return request ID")
    void testRequestUserInputSuccess() throws Exception {
        mockServer.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        Mono<String> result = client.requestUserInput("agent-123", "TestAgent", null);

        StepVerifier.create(result)
                .assertNext(requestId -> assertNotNull(requestId))
                .verifyComplete();

        // Verify request
        RecordedRequest request = mockServer.takeRequest();
        assertNotNull(request);
    }

    @Test
    @DisplayName("requestUserInput with schema should work")
    void testRequestUserInputWithSchema() throws Exception {
        mockServer.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        // Use a Map instead of Object for JSON serialization
        Map<String, Object> schema = Map.of("type", "object", "properties", Map.of());

        Mono<String> result = client.requestUserInput("agent-123", "TestAgent", schema);

        StepVerifier.create(result)
                .assertNext(requestId -> assertNotNull(requestId))
                .verifyComplete();
    }

    @Test
    @DisplayName("shutdown should clean up resources")
    void testShutdown() {
        // Should not throw
        client.shutdown();
    }

    @Test
    @DisplayName("Client should be creatable with config")
    void testConstructor() {
        StudioClient testClient = new StudioClient(config);
        assertNotNull(testClient);
        testClient.shutdown();
    }

    @Test
    @DisplayName("Multiple operations should work in sequence")
    void testMultipleOperations() throws Exception {
        // Register run
        mockServer.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        StepVerifier.create(client.registerRun()).verifyComplete();

        // Push message
        mockServer.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        Msg msg =
                Msg.builder()
                        .name("TestAgent")
                        .role(MsgRole.ASSISTANT)
                        .content(TextBlock.builder().text("Test").build())
                        .build();
        StepVerifier.create(client.pushMessage(msg)).verifyComplete();

        // Request input
        mockServer.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        StepVerifier.create(client.requestUserInput("agent-1", "Agent", null))
                .assertNext(id -> assertNotNull(id))
                .verifyComplete();
    }

    /**
     * Every Studio call blocks inside {@code Mono.fromCallable} on an OkHttp
     * {@code Call.execute()}. {@code StudioMessageHook} subscribes to {@code pushMessage} from
     * the agent's own reactive chain and documents itself as "send to Studio asynchronously
     * (fire and forget) — don't block agent execution", so the blocking call must not run on the
     * subscriber's thread.
     */
    @Test
    @DisplayName("pushMessage should keep the blocking HTTP call off a non-blocking subscriber")
    void testPushMessageRunsOffTheSubscriberThread() {
        mockServer.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        Msg msg =
                Msg.builder()
                        .name("TestAgent")
                        .role(MsgRole.ASSISTANT)
                        .content(TextBlock.builder().text("Hello Studio!").build())
                        .build();

        Boolean onNonBlockingThread = signalledOnNonBlockingThread(client.pushMessage(msg));

        assertNotNull(onNonBlockingThread, "pushMessage must emit a terminal signal");
        assertFalse(
                onNonBlockingThread,
                "the blocking Studio HTTP call must not run on the subscriber's non-blocking"
                        + " thread");
    }

    @Test
    @DisplayName(
            "requestUserInput should keep the blocking HTTP call off a non-blocking subscriber")
    void testRequestUserInputRunsOffTheSubscriberThread() {
        mockServer.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        Boolean onNonBlockingThread =
                signalledOnNonBlockingThread(client.requestUserInput("agent-1", "Agent", null));

        assertNotNull(onNonBlockingThread, "requestUserInput must emit a terminal signal");
        assertFalse(
                onNonBlockingThread,
                "the blocking Studio HTTP call must not run on the subscriber's non-blocking"
                        + " thread");
    }

    /**
     * Subscribes from a Reactor non-blocking thread and reports whether the terminal signal was
     * emitted there. The signal travels the same thread that ran the blocking call, so this needs
     * no instrumentation inside the client. Returns {@code null} when the operation emitted no
     * signal at all, so a broken assertion cannot pass by accident.
     */
    private <T> Boolean signalledOnNonBlockingThread(Mono<T> operation) {
        AtomicReference<Boolean> onNonBlockingThread = new AtomicReference<>();
        StepVerifier.create(
                        operation
                                .doOnSuccess(
                                        ignored ->
                                                onNonBlockingThread.set(
                                                        Schedulers.isInNonBlockingThread()))
                                .doOnError(
                                        error ->
                                                onNonBlockingThread.set(
                                                        Schedulers.isInNonBlockingThread()))
                                .onErrorResume(error -> Mono.empty())
                                .subscribeOn(Schedulers.parallel()))
                .thenConsumeWhile(value -> true)
                .verifyComplete();
        return onNonBlockingThread.get();
    }
}
