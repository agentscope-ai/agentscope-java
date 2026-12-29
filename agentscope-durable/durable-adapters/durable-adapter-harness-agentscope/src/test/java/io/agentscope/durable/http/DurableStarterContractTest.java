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

package io.agentscope.durable.http;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableProtocol;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.ControlCommand;
import io.agentscope.durable.DurableTypes.ControlKind;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.http.DurableHttpApi.Authorizer;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import io.agentscope.extensions.durable.webflux.DurableWebFlux;
import io.agentscope.extensions.durable.webmvc.DurableWebMvc;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.ServerResponse;

/** Exercise the same HTTP contract through each Boot starter and a real listening server. */
class DurableStarterContractTest {
    @TempDir Path directory;
    private final HttpClient client = HttpClient.newHttpClient();

    @ParameterizedTest
    @EnumSource(
            value = WebApplicationType.class,
            names = {"SERVLET", "REACTIVE"})
    @Timeout(45)
    void publicAndPrivateRoutes(WebApplicationType type) throws Exception {
        boolean servlet = type == WebApplicationType.SERVLET;
        try (var host =
                new SpringApplicationBuilder(
                                Host.class, servlet ? ServletRoutes.class : ReactiveRoutes.class)
                        .web(type)
                        .run(
                                "--server.port=0",
                                "--server.address=127.0.0.1",
                                "--server.shutdown=immediate",
                                "--test.directory=" + directory)) {
            assertEquals(servlet, !host.getBeansOfType(DurableWebMvc.class).isEmpty());
            assertEquals(!servlet, !host.getBeansOfType(DurableWebFlux.class).isEmpty());
            var base =
                    URI.create(
                            "http://127.0.0.1:"
                                    + host.getEnvironment()
                                            .getRequiredProperty("local.server.port"));
            var key = new SessionKey("tenant", "roundtrip");
            try (var api =
                    DurableRuntime.builder()
                            .transport(new DurableHttp(base.resolve("/api")))
                            .build()) {
                var turn = api.createSession(key, "agent").submit("request", "hello");
                var before = turn.status();
                assertEquals(
                        403, control(base, key, turn.turnId(), "main", ControlKind.CANCEL, null));
                assertEquals(
                        403,
                        control(base, key, turn.turnId(), "main", ControlKind.RESPOND, "other"));
                assertEquals(
                        403,
                        control(base, key, turn.turnId(), "other", ControlKind.RESPOND, "allowed"));
                assertEquals(
                        403, control(base, key, "other", "main", ControlKind.RESPOND, "allowed"));
                // This interaction does not exist. The authorized request reaches the backend.
                assertEquals(
                        404,
                        control(base, key, turn.turnId(), "main", ControlKind.RESPOND, "allowed"));
                assertEquals(before, turn.status());
            }
            var backend = new HttpSessionBackend(base.resolve("/backend"));
            byte[] data = "shared object".getBytes(StandardCharsets.UTF_8);
            assertArrayEquals(data, backend.readObject(key, backend.putObject(key, data)));

            var events = base.resolve("/events?namespace=tenant&sessionId=roundtrip");
            String first = firstCursor(HttpRequest.newBuilder(events));
            assertNotEquals(
                    first,
                    firstCursor(HttpRequest.newBuilder(events).header("Last-Event-ID", first)));
            error(base.resolve("/events?namespace=tenant&sessionId=roundtrip&threadId=other"), 403);
            error(base.resolve("/events?namespace=denied&sessionId=roundtrip"), 403);
            error(
                    base.resolve("/events?namespace=tenant&namespace=denied&sessionId=roundtrip"),
                    400);
            if (servlet) {
                var busy =
                        client.send(
                                HttpRequest.newBuilder(base.resolve("/busy")).build(),
                                BodyHandlers.ofString());
                assertEquals(503, busy.statusCode());
                assertEquals("UNAVAILABLE", DurableJson.parse(busy.body()).path("code").asText());
            }
            var hands = base.resolve("/hands/commands/stream");
            error(hands, 403);
            try (var input =
                    new BufferedReader(
                            new InputStreamReader(
                                    client.send(
                                                    HttpRequest.newBuilder(hands)
                                                            .header("X-Worker", "test")
                                                            .build(),
                                                    BodyHandlers.ofInputStream())
                                            .body(),
                                    StandardCharsets.UTF_8))) {
                assertEquals(":heartbeat", input.readLine());
            }
            var unmounted =
                    client.send(
                            HttpRequest.newBuilder(base.resolve("/executor")).build(),
                            BodyHandlers.discarding());
            assertEquals(404, unmounted.statusCode());
        }
    }

    private String firstCursor(HttpRequest.Builder request) throws Exception {
        var response =
                client.send(
                        request.timeout(Duration.ofSeconds(5)).build(),
                        BodyHandlers.ofInputStream());
        try (var lines =
                new BufferedReader(
                        new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            assertEquals(200, response.statusCode());
            assertTrue(
                    response.headers()
                            .firstValue("Content-Type")
                            .orElseThrow()
                            .startsWith("text/event-stream"));
            return lines.lines()
                    .filter(line -> line.startsWith("id:"))
                    .map(line -> line.substring(3).stripLeading())
                    .findFirst()
                    .orElseThrow();
        }
    }

    private void error(URI uri, int status) throws Exception {
        var response = client.send(HttpRequest.newBuilder(uri).build(), BodyHandlers.ofString());
        assertEquals(status, response.statusCode());
        var error = DurableJson.parse(response.body());
        assertEquals(DurableHttp.VERSION, error.path("version").asText());
        assertEquals("INVALID", error.path("code").asText());
    }

    private int control(
            URI base, SessionKey key, String turn, String thread, ControlKind kind, String target)
            throws Exception {
        var command =
                new ControlCommand(
                        turn,
                        "cmd",
                        kind,
                        target,
                        target == null ? null : DurableJson.value(true),
                        0);
        var body =
                DurableProtocol.request(
                        DurableProtocol.Endpoint.USER,
                        "control",
                        Map.of("session", key, "threadId", thread, "command", command));
        return client.send(
                        HttpRequest.newBuilder(base.resolve("/api"))
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                                .build(),
                        BodyHandlers.ofString())
                .statusCode();
    }

    private static <R> Authorizer<R> policy() {
        return Authorizer.scoped(
                (request, scope) -> {
                    tenant(scope.namespace());
                    if ("other".equals(scope.threadId())) throw new SecurityException();
                    if ("control".equals(scope.operation())
                            && (scope.controlKind() != ControlKind.RESPOND
                                    || !"main".equals(scope.threadId())
                                    || !"allowed".equals(scope.target())
                                    || "other".equals(scope.turnId())))
                        throw new SecurityException();
                });
    }

    private static void tenant(String namespace) {
        if (!"tenant".equals(namespace)) throw new SecurityException();
    }

    private static void worker(String header) {
        if (!"test".equals(header)) throw new SecurityException();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class Host {
        @Bean
        SessionBackend backend(@Value("${test.directory}") Path data) {
            return LocalBackend.open(data);
        }

        @Bean
        DurableRuntime runtime(SessionBackend backend) {
            return DurableRuntime.builder().backend(backend).definition("agent", "v1", "1").build();
        }

        @Bean
        SseHandsExecutor hands(SessionBackend backend) {
            var hands = new SseHandsExecutor();
            hands.bind("hands", backend);
            return hands;
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class ServletRoutes {
        @Bean
        RouterFunction<ServerResponse> saturatedStream(DurableRuntime runtime) {
            var busy =
                    new DurableWebMvc(
                            task -> {
                                throw new TaskRejectedException("Busy");
                            });
            return busy.events("/busy", runtime, (r, op, ns, key) -> tenant(ns));
        }

        @Bean
        RouterFunction<ServerResponse> endpoints(
                DurableWebMvc web,
                DurableRuntime runtime,
                SessionBackend backend,
                SseHandsExecutor hands) {
            return web.publicApi("/api", "/events", runtime, policy())
                    .and(web.backend("/backend", backend, (r, op, key) -> tenant(key.namespace())))
                    .and(
                            web.hands(
                                    "/hands",
                                    hands,
                                    (r, op, key) -> worker(r.headers().firstHeader("X-Worker"))));
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class ReactiveRoutes {
        @Bean
        org.springframework.web.reactive.function.server.RouterFunction<
                        org.springframework.web.reactive.function.server.ServerResponse>
                endpoints(
                        DurableWebFlux web,
                        DurableRuntime runtime,
                        SessionBackend backend,
                        SseHandsExecutor hands) {
            return web.publicApi("/api", "/events", runtime, policy())
                    .and(web.backend("/backend", backend, (r, op, key) -> tenant(key.namespace())))
                    .and(
                            web.hands(
                                    "/hands",
                                    hands,
                                    (r, op, key) -> worker(r.headers().firstHeader("X-Worker"))));
        }
    }
}
