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

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.Msg;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class A2aRestStreamingTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final String STREAM = "POST /rest/message:stream";
    private static final String CANCEL = "POST /rest/tasks/t1:cancel";
    private static final String CANCELLED_TASK =
            """
            {"id":"t1","contextId":"ctx","status":{"state":"TASK_STATE_CANCELED"}}
            """;
    private static final String PROGRESS =
            """
            data: {"task":{"id":"t1","contextId":"ctx","status":{"state":"TASK_STATE_WORKING"}}}

            data: {"artifactUpdate":{"taskId":"t1","contextId":"ctx","artifact":{"artifactId":"a","parts":[{"text":"hello"}]}}}

            """;
    private static final String DONE =
            """
            data: {"statusUpdate":{"taskId":"t1","contextId":"ctx","status":{"state":"TASK_STATE_COMPLETED"}}}

            """;

    private final Msg input = Msg.builder().textContent("hi").build();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final CompletableFuture<OutputStream> openStream = new CompletableFuture<>();
    private final CompletableFuture<Void> cancelled = new CompletableFuture<>();
    private HttpServer server;

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void callAndStreamEventsReturnTheSameResultOnce() throws Exception {
        A2aAgent agent = agent(PROGRESS + DONE, false);
        Msg result = agent.call(input).block(TIMEOUT);
        assertNotNull(result);
        assertEquals("hello", result.getTextContent());
        var results =
                agent.streamEvents(input)
                        .ofType(AgentResultEvent.class)
                        .map(event -> event.getResult().getTextContent())
                        .collectList()
                        .block(TIMEOUT);
        assertEquals(List.of(result.getTextContent()), results);
        assertEquals(List.of(STREAM, STREAM), requests);
    }

    @Test
    void cancellingAfterFirstDeltaCancelsTheOriginalRestTask() throws Exception {
        A2aAgent agent = agent(PROGRESS, true);
        // next() cancels the subscription once a delta proves the task has reached the client.
        var first =
                agent.streamEvents(input).ofType(TextBlockDeltaEvent.class).next().block(TIMEOUT);
        assertNotNull(first);
        assertEquals("hello", first.getDelta());
        cancelled.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        assertEquals(List.of(STREAM, CANCEL), requests);
    }

    @Test
    void cancellingBeforeTaskClosesOnlyTheStream() throws Exception {
        var reply = agent(": waiting\n\n", true).call(input).toFuture();
        OutputStream out = openStream.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        assertTrue(reply.cancel(true));
        // The socket can buffer some writes before the peer's disconnect becomes visible.
        byte[] comment = (":" + " ".repeat(8192) + "\n\n").getBytes(UTF_8);
        assertThrows(
                IOException.class,
                () -> {
                    for (int i = 0; i < 256; i++) {
                        out.write(comment);
                        out.flush();
                    }
                });
        assertEquals(List.of(STREAM), requests);
    }

    @Test
    void prematureEofDoesNotResendOverJsonRpc() throws Exception {
        A2aAgent agent = agent(PROGRESS, false);
        var error =
                assertThrows(IllegalStateException.class, () -> agent.call(input).block(TIMEOUT));
        assertEquals("A2A stream completed before final response.", error.getMessage());
        assertEquals(List.of(STREAM), requests);
    }

    private A2aAgent agent(String events, boolean keepOpen) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    String request = exchange.getRequestMethod() + " " + exchange.getRequestURI();
                    requests.add(request);
                    exchange.getRequestBody().readAllBytes();
                    if (!STREAM.equals(request) && !CANCEL.equals(request)) {
                        exchange.sendResponseHeaders(404, -1);
                        exchange.close();
                        return;
                    }
                    boolean stream = STREAM.equals(request);
                    String type = stream ? "text/event-stream" : "application/json";
                    exchange.getResponseHeaders().set("Content-Type", type);
                    exchange.sendResponseHeaders(200, 0);
                    OutputStream out = exchange.getResponseBody();
                    out.write((stream ? events : CANCELLED_TASK).getBytes(UTF_8));
                    if (stream && keepOpen) {
                        out.flush();
                        openStream.complete(out);
                        return;
                    }
                    out.close();
                    if (!stream) {
                        cancelled.complete(null);
                    }
                });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        AgentCard card =
                AgentCard.builder()
                        .name("remote")
                        .description("streaming")
                        .version("1")
                        .defaultInputModes(List.of("text"))
                        .defaultOutputModes(List.of("text"))
                        .skills(List.of())
                        .capabilities(AgentCapabilities.builder().streaming(true).build())
                        .supportedInterfaces(
                                List.of(
                                        new AgentInterface("HTTP+JSON", base + "/rest"),
                                        new AgentInterface("JSONRPC", base + "/rpc")))
                        .build();
        return A2aAgent.builder().name("remote").agentCard(card).build();
    }
}
