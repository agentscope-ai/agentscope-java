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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.message.Msg;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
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
import reactor.core.scheduler.Schedulers;

class A2aAgentTransportTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private String base;
    private AgentInterface rest;
    private AgentInterface rpc;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::respond);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        rest = new AgentInterface("HTTP+JSON", base + "/api/", "team");
        rpc = new AgentInterface("JSONRPC", base + "/rpc");
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void callsRestOnlyAgentWithoutConfiguration() {
        var agent =
                A2aAgent.builder()
                        .name("demo")
                        .agentCardResolver(
                                name -> {
                                    assertFalse(Schedulers.isInNonBlockingThread());
                                    return card(rest);
                                })
                        .build();
        Msg result =
                agent.call(Msg.builder().textContent("hello").build())
                        .subscribeOn(Schedulers.parallel())
                        .block(Duration.ofSeconds(5));
        assertNotNull(result);
        assertEquals("ok", result.getTextContent());
        assertEquals(List.of("POST /api/team/message:send 1.0"), requests);
    }

    @Test
    void followsInterfaceOrderOnEachCall() {
        var current = new AtomicReference<>(card(rest, rpc));
        var agent =
                A2aAgent.builder().name("demo").agentCardResolver(name -> current.get()).build();
        call(agent);
        current.set(card(rpc, rest));
        call(agent);
        assertEquals(
                List.of("POST /api/team/message:send 1.0", "POST /rpc 1.0 SendMessage"), requests);
    }

    @Test
    void honorsClientPreference() {
        var config =
                A2aAgentConfig.builder()
                        .clientConfig(
                                new ClientConfig.Builder().setUseClientPreference(true).build())
                        .build();
        call(agent(rest, rpc).a2aAgentConfig(config).build());
        assertEquals(List.of("POST /rpc 1.0 SendMessage"), requests);
    }

    @Test
    void explicitTransportsReplaceDefaults() {
        var config =
                A2aAgentConfig.builder()
                        .withTransport(JSONRPCTransport.class, new JSONRPCTransportConfig())
                        .build();
        call(agent(rest, rpc).a2aAgentConfig(config).build());
        assertThrows(
                A2AClientException.class, () -> call(agent(rest).a2aAgentConfig(config).build()));
        assertEquals(List.of("POST /rpc 1.0 SendMessage"), requests);
    }

    @Test
    void skipsIncompatibleVersionsBeforeMatchingTheBinding() {
        var legacy = new AgentInterface("JSONRPC", base + "/old", null, "0.3.0");
        var grpc = new AgentInterface("GRPC", base + "/grpc");
        var blank = new AgentInterface("HTTP+JSON", " ");
        call(agent(legacy, grpc, blank, rest).build());
        call(agent(rest, legacy).build());
        call(agent(legacy, new AgentInterface("JSONRPC", base + "/new", null, "1.0.0")).build());
        assertEquals(
                List.of(
                        "POST /api/team/message:send 1.0",
                        "POST /api/team/message:send 1.0",
                        "POST /new 1.0 SendMessage"),
                requests);
    }

    @Test
    void refusesUnknownVersionsAndUnconfiguredBindingsBeforeSending() {
        var future = new AgentInterface("JSONRPC", base + "/future", null, "1.01");
        assertThrows(A2AClientException.class, () -> call(agent(future).build()));
        assertThrows(
                A2AClientException.class,
                () -> call(agent(new AgentInterface("GRPC", base + "/grpc")).build()));
        assertTrue(requests.isEmpty());
    }

    @Test
    void doesNotResendAfterRestFailure() {
        var denied = new AgentInterface("HTTP+JSON", base + "/denied");
        assertThrows(A2AClientException.class, () -> call(agent(denied, rpc).build()));
        assertEquals(List.of("POST /denied/message:send 1.0"), requests);
    }

    private static void call(A2aAgent agent) {
        Msg result =
                agent.call(Msg.builder().textContent("hello").build()).block(Duration.ofSeconds(5));
        assertNotNull(result);
        assertEquals("ok", result.getTextContent());
    }

    private static A2aAgent.Builder agent(AgentInterface... endpoints) {
        return A2aAgent.builder().name("demo").agentCard(card(endpoints));
    }

    private static AgentCard card(AgentInterface... endpoints) {
        return AgentCard.builder()
                .name("demo")
                .description("test")
                .version("2.5")
                .capabilities(AgentCapabilities.builder().streaming(false).build())
                .defaultInputModes(List.of("text"))
                .defaultOutputModes(List.of("text"))
                .skills(List.of())
                .supportedInterfaces(List.of(endpoints))
                .build();
    }

    private void respond(HttpExchange exchange) throws IOException {
        var body = JSON.readTree(exchange.getRequestBody());
        String path = exchange.getRequestURI().getPath();
        requests.add(
                exchange.getRequestMethod()
                        + " "
                        + path
                        + " "
                        + exchange.getRequestHeaders().getFirst("A2A-Version")
                        + (body.has("method") ? " " + body.get("method").asText() : ""));
        String reply =
                """
                {"message":{"messageId":"reply","role":"ROLE_AGENT","parts":[{"text":"ok"}]}}
                """;
        if (body.has("jsonrpc")) {
            reply = "{\"jsonrpc\":\"2.0\",\"id\":" + body.get("id") + ",\"result\":" + reply + "}";
        }
        boolean denied = path.startsWith("/denied/");
        byte[] bytes =
                (denied ? "{\"code\":401,\"message\":\"unauthorized\"}" : reply)
                        .getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(denied ? 401 : 200, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
