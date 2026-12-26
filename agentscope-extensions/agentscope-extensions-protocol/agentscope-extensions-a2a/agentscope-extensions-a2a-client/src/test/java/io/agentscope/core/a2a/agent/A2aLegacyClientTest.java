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

package io.agentscope.core.a2a.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.a2a.agent.card.WellKnownAgentCardResolver;
import io.agentscope.core.a2a.agent.message.MessageConstants;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.a2aproject.sdk.client.config.ClientConfig;
import org.a2aproject.sdk.client.transport.jsonrpc.JSONRPCTransport;
import org.a2aproject.sdk.client.transport.jsonrpc.JSONRPCTransportConfig;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Checks the actual 0.3 wire format independently of the SDK's message classes. */
class A2aLegacyClientTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String MESSAGE =
            """
            {"kind":"message","role":"agent","messageId":"reply",
             "parts":[{"kind":"text","text":"hello"}]}
            """;

    private static final String WORKING =
            """
            {"kind":"task","id":"t1","contextId":"s1","status":{"state":"working"}}
            """;
    private static final String CHUNK =
            """
            {"kind":"artifact-update","taskId":"t1","contextId":"s1","artifact":{
             "artifactId":"a1","parts":[{"kind":"text","text":"hello"}]}}
            """;

    private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    private final List<String> versions = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private String baseUrl;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
        assertFalse(versions.contains("1.0"), versions::toString);
    }

    @Test
    void sendsBlockingMessageToLegacyInterfaceWithCallIdentity() {
        replyWith(MESSAGE);
        RuntimeContext context = RuntimeContext.builder().userId("alice").sessionId("s1").build();
        Msg result = fixedAgent(false).call(List.of(input()), context).block(TIMEOUT);

        assertNotNull(result);
        assertEquals("hello", result.getTextContent());
        assertEquals(1, requests.size());
        JsonNode request = requests.get(0);
        assertEquals("message/send", request.path("method").asText());
        assertTrue(request.at("/params/configuration/blocking").asBoolean());
        JsonNode message = request.at("/params/message");
        assertEquals("user", message.path("role").asText());
        assertEquals("text", message.at("/parts/0/kind").asText());
        assertEquals("hi", message.at("/parts/0/text").asText());
        assertEquals("s1", message.path("contextId").asText());
        assertEquals(
                "alice",
                message.path("metadata").path(MessageConstants.USER_ID_METADATA_KEY).asText());
    }

    @Test
    void discoversAndCallsLegacyAgentWithoutManualTransportConfiguration() {
        String card =
                """
                {"name":"remote","description":"legacy","version":"2.0","protocolVersion":"0.3.0",
                 "url":"%s/rpc","preferredTransport":"JSONRPC","capabilities":{"streaming":false},
                 "defaultInputModes":["text"],"defaultOutputModes":["text"],"skills":[]}
                """
                        .formatted(baseUrl);
        server.createContext("/.well-known/agent-card.json", exchange -> json(exchange, card));
        replyWith(MESSAGE);
        A2aAgent agent =
                A2aAgent.builder()
                        .name("remote")
                        .agentCardResolver(
                                WellKnownAgentCardResolver.builder().baseUrl(baseUrl).build())
                        .build();

        Msg result = agent.call(input()).block(TIMEOUT);

        assertNotNull(result);
        assertEquals("hello", result.getTextContent());
        assertEquals(1, requests.size());
        assertEquals("message/send", requests.get(0).path("method").asText());
    }

    @Test
    void streamsAnArtifactAndDeliversExactlyOneFinalResult() {
        streamResults(
                WORKING,
                CHUNK,
                """
                {"kind":"status-update","taskId":"t1","contextId":"s1","final":true,
                 "status":{"state":"completed","message":%s}}
                """
                        .formatted(MESSAGE));
        A2aAgent agent = fixedAgent(true);

        List<AgentEvent> events = agent.streamEvents(input()).collectList().block(TIMEOUT);
        Msg reply = agent.call(input()).block(TIMEOUT);

        assertNotNull(events);
        assertNotNull(reply);
        assertEquals("hello", reply.getTextContent());
        assertEquals(
                List.of("hello"),
                events.stream()
                        .filter(TextBlockDeltaEvent.class::isInstance)
                        .map(event -> ((TextBlockDeltaEvent) event).getDelta())
                        .toList());
        assertEquals(
                List.of(reply.getTextContent()),
                events.stream()
                        .filter(AgentResultEvent.class::isInstance)
                        .map(event -> ((AgentResultEvent) event).getResult().getTextContent())
                        .toList());
        assertEquals(2, requests.size());
        requests.forEach(
                request -> assertEquals("message/stream", request.path("method").asText()));
    }

    @ParameterizedTest
    @CsvSource({
        "input-required,TASK_STATE_INPUT_REQUIRED",
        "auth-required,TASK_STATE_AUTH_REQUIRED"
    })
    void waitingTaskKeepsItsRemoteIdAndState(String state, String expected) {
        streamResults(
                WORKING,
                """
                {"kind":"status-update","taskId":"t1","contextId":"s1","final":true,
                 "status":{"state":"%s","message":%s}}
                """
                        .formatted(state, MESSAGE));

        Msg reply = fixedAgent(true).call(input()).block(TIMEOUT);

        assertNotNull(reply);
        assertEquals("hello", reply.getTextContent());
        assertEquals("t1", reply.getMetadata().get(MessageConstants.TASK_ID_METADATA_KEY));
        assertEquals(expected, reply.getMetadata().get(MessageConstants.TASK_STATE_METADATA_KEY));
    }

    @Test
    void rejectsPrematureStreamEndWithoutResending() {
        streamResults(WORKING, CHUNK);
        IllegalStateException error =
                assertThrows(
                        IllegalStateException.class,
                        () -> fixedAgent(true).call(input()).block(TIMEOUT));
        assertTrue(error.getMessage().contains("before final response"), error::getMessage);
        assertEquals(1, requests.size());
    }

    @Test
    void timeoutBeforeTaskAssignmentDoesNotCancelAnUnknownTaskOrRetry() {
        CompletableFuture<Boolean> requestReceived = new CompletableFuture<>();
        server.createContext(
                "/rpc",
                exchange -> {
                    recordRequest(exchange);
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, 0);
                    exchange.getResponseBody().flush();
                    requestReceived.complete(true);
                });
        CompletableFuture<Msg> call =
                fixedAgent(true).call(input()).timeout(Mono.fromFuture(requestReceived)).toFuture();
        ExecutionException failure =
                assertThrows(
                        ExecutionException.class,
                        () -> call.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS));
        assertTrue(failure.getCause() instanceof TimeoutException);
        assertEquals(
                List.of("message/stream"),
                requests.stream().map(request -> request.path("method").asText()).toList());
    }

    @Test
    void resolvesTheCardOffTheReactorEventLoop() {
        replyWith(MESSAGE);
        AgentCard card =
                card(false)
                        .supportedInterfaces(
                                List.of(
                                        new AgentInterface(
                                                "JSONRPC", baseUrl + "/rpc", null, "0.3.1")))
                        .build();
        A2aAgent agent =
                A2aAgent.builder()
                        .name("remote")
                        .agentCardResolver(
                                name -> {
                                    assertFalse(Schedulers.isInNonBlockingThread());
                                    return card;
                                })
                        .build();
        Msg reply = agent.call(input()).subscribeOn(Schedulers.parallel()).block(TIMEOUT);
        assertEquals("hello", reply.getTextContent());
    }

    @Test
    void rejectsUnfinishedBlockingTaskWithoutPolling() {
        replyWith(WORKING);
        IllegalStateException error =
                assertThrows(
                        IllegalStateException.class,
                        () -> fixedAgent(false).call(input()).block(TIMEOUT));
        assertTrue(error.getMessage().contains("t1"), error::getMessage);
        assertTrue(error.getMessage().contains("WORKING"), error::getMessage);
        assertEquals(1, requests.size());
    }

    @Test
    void explicitClientOptionsOverrideStreamingAndTranslatePollingToNonBlocking() {
        replyWith(MESSAGE);
        ClientConfig config =
                ClientConfig.builder()
                        .setStreaming(false)
                        .setPolling(true)
                        .setHistoryLength(4)
                        .setAcceptedOutputModes(List.of("text"))
                        .setMetadata(Map.of("trace", "abc"))
                        .build();
        A2aAgent agent =
                fixedAgentBuilder(true)
                        .a2aAgentConfig(A2aAgentConfig.builder().clientConfig(config).build())
                        .build();

        Msg reply = agent.call(input()).block(TIMEOUT);

        assertNotNull(reply);
        assertEquals("hello", reply.getTextContent());
        assertEquals(1, requests.size());
        JsonNode request = requests.get(0);
        assertEquals("message/send", request.path("method").asText());
        JsonNode configuration = request.at("/params/configuration");
        assertFalse(configuration.path("blocking").asBoolean(true));
        assertEquals(4, configuration.path("historyLength").asInt());
        assertEquals("text", configuration.at("/acceptedOutputModes/0").asText());
        assertEquals("abc", request.at("/params/metadata/trace").asText());
    }

    @Test
    void authenticationFailureDoesNotRetryWithAnotherProtocol() {
        server.createContext(
                "/rpc",
                exchange -> {
                    try (exchange) {
                        recordRequest(exchange);
                        exchange.sendResponseHeaders(401, -1);
                    }
                });
        RuntimeException error =
                assertThrows(
                        RuntimeException.class,
                        () -> fixedAgent(false).call(input()).block(TIMEOUT));
        assertTrue(
                error.getMessage()
                        .contains(
                                "Authentication failed: Client credentials are missing or invalid"),
                error::getMessage);
        assertEquals(1, requests.size());
        assertEquals("message/send", requests.get(0).path("method").asText());
    }

    @Test
    void cancellingOneStreamStopsItsTaskAfterAnotherSessionHasCompleted() throws Exception {
        CompletableFuture<String> cancelled = new CompletableFuture<>();
        CompletableFuture<String> firstDelta = new CompletableFuture<>();
        server.createContext(
                "/rpc",
                exchange -> {
                    JsonNode request = recordRequest(exchange);
                    if ("tasks/cancel".equals(request.path("method").asText())) {
                        json(exchange, envelope(request, WORKING.replace("working", "canceled")));
                        cancelled.complete(request.at("/params/id").asText());
                    } else if ("s1".equals(request.at("/params/message/contextId").asText())) {
                        // Keep the first stream open until the client cancels its subscription.
                        writeEvents(exchange, request, WORKING, CHUNK);
                    } else {
                        try (exchange) {
                            writeEvents(exchange, request, MESSAGE);
                        }
                    }
                });
        A2aAgent agent = fixedAgent(true);
        RuntimeContext session1 = RuntimeContext.builder().sessionId("s1").build();
        RuntimeContext session2 = RuntimeContext.builder().sessionId("s2").build();
        CompletableFuture<Void> first =
                agent.streamEvents(List.of(input()), session1)
                        .ofType(TextBlockDeltaEvent.class)
                        .doOnNext(delta -> firstDelta.complete(delta.getDelta()))
                        .then()
                        .toFuture();
        try {
            assertEquals("hello", firstDelta.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS));
            Msg second = agent.call(List.of(input()), session2).block(TIMEOUT);
            assertNotNull(second);
            assertEquals("hello", second.getTextContent());
            assertFalse(first.isDone());
        } finally {
            first.cancel(true);
        }
        assertEquals("t1", cancelled.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS));
        assertEquals(3, requests.size());
        assertEquals(1, requests.get(1).at("/params/message/parts").size());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void prefersCurrentEndpointRegardlessOfInterfaceOrder(boolean legacyFirst) {
        List<String> headers = new CopyOnWriteArrayList<>();
        server.createContext(
                "/current",
                exchange -> {
                    JsonNode request = JSON.readTree(exchange.getRequestBody());
                    headers.add(exchange.getRequestHeaders().getFirst("A2A-Version"));
                    requests.add(request);
                    json(
                            exchange,
                            envelope(
                                    request,
                                    """
                                    {"message":{"role":"ROLE_AGENT","messageId":"current",
                                     "parts":[{"text":"modern"}]}}
                                    """));
                });
        AgentInterface legacy = new AgentInterface("JSONRPC", baseUrl + "/rpc", null, "0.3");
        AgentInterface current = new AgentInterface("JSONRPC", baseUrl + "/current", null, "1.0");
        AgentCard mixed =
                card(false)
                        .supportedInterfaces(
                                legacyFirst ? List.of(legacy, current) : List.of(current, legacy))
                        .build();
        Msg result =
                A2aAgent.builder()
                        .name("remote")
                        .agentCard(mixed)
                        .build()
                        .call(input())
                        .block(TIMEOUT);
        assertEquals("modern", result.getTextContent());
        assertEquals(List.of("1.0"), headers);
        assertEquals("SendMessage", requests.get(0).path("method").asText());
    }

    @Test
    void respectsExplicitTransportsInsteadOfSilentlyReplacingThem() {
        replyWith(MESSAGE);
        A2aAgent agent =
                fixedAgentBuilder(false)
                        .a2aAgentConfig(
                                A2aAgentConfig.builder()
                                        .withTransport(
                                                JSONRPCTransport.class,
                                                new JSONRPCTransportConfig())
                                        .build())
                        .build();
        A2AClientException error =
                assertThrows(A2AClientException.class, () -> agent.call(input()).block(TIMEOUT));
        assertTrue(error.getMessage().contains("Custom A2A transports"));
        assertTrue(requests.isEmpty());
    }

    @Test
    void doesNotInterpretUnknownVersionsAsLegacyJsonRpc() {
        replyWith(MESSAGE);
        AgentCard unsupported =
                card(false)
                        .supportedInterfaces(
                                List.of(
                                        new AgentInterface(
                                                "JSONRPC", baseUrl + "/rpc", null, "0.30")))
                        .build();
        A2aAgent agent = A2aAgent.builder().name("remote").agentCard(unsupported).build();
        assertThrows(A2AClientException.class, () -> agent.call(input()).block(TIMEOUT));
        assertTrue(requests.isEmpty());
    }

    @Test
    void acceptsAnExplicitLegacyUrlWithoutModernInterfaces() {
        replyWith(MESSAGE);
        AgentCard legacy = card(false).supportedInterfaces(List.of()).url(baseUrl + "/rpc").build();
        Msg result =
                A2aAgent.builder()
                        .name("remote")
                        .agentCard(legacy)
                        .build()
                        .call(input())
                        .block(TIMEOUT);
        assertEquals("hello", result.getTextContent());
        assertEquals("message/send", requests.get(0).path("method").asText());
    }

    private A2aAgent fixedAgent(boolean streaming) {
        return fixedAgentBuilder(streaming).build();
    }

    private AgentCard.Builder card(boolean streaming) {
        return AgentCard.builder()
                .name("remote")
                .description("legacy")
                .version("2.0")
                .capabilities(AgentCapabilities.builder().streaming(streaming).build())
                .defaultInputModes(List.of("text"))
                .defaultOutputModes(List.of("text"))
                .skills(List.of());
    }

    private A2aAgent.Builder fixedAgentBuilder(boolean streaming) {
        AgentCard card =
                card(streaming)
                        .supportedInterfaces(
                                List.of(
                                        new AgentInterface(
                                                "JSONRPC", baseUrl + "/rpc", null, "0.3.0")))
                        .build();
        return A2aAgent.builder().name("remote").agentCard(card);
    }

    private static Msg input() {
        return Msg.builder().role(MsgRole.USER).textContent("hi").build();
    }

    private void replyWith(String result) {
        server.createContext(
                "/rpc",
                exchange -> {
                    JsonNode request = recordRequest(exchange);
                    json(exchange, envelope(request, result));
                });
    }

    private void streamResults(String... results) {
        server.createContext(
                "/rpc",
                exchange -> {
                    try (exchange) {
                        writeEvents(exchange, recordRequest(exchange), results);
                    }
                });
    }

    private static void writeEvents(HttpExchange exchange, JsonNode request, String... results)
            throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        for (String result : results) {
            String frame = "data: " + envelope(request, result.replace("\n", "")) + "\n\n";
            exchange.getResponseBody().write(frame.getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
        }
    }

    private JsonNode recordRequest(HttpExchange exchange) throws IOException {
        JsonNode request = JSON.readTree(exchange.getRequestBody());
        requests.add(request);
        versions.add(exchange.getRequestHeaders().getFirst("A2A-Version"));
        return request;
    }

    private static String envelope(JsonNode request, String result) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + request.get("id") + ",\"result\":" + result + "}";
    }

    private static void json(HttpExchange exchange, String body) throws IOException {
        try (exchange) {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
