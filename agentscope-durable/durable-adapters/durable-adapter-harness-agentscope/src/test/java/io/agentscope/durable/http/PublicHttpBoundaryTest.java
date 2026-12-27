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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.Restoration;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.SessionQuery;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import io.agentscope.extensions.durable.webflux.DurableWebFlux;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class PublicHttpBoundaryTest {
    @TempDir Path directory;

    @Test
    void authorizesSessionUsersAndReverseTurnScopesBeforeAccess() {
        try (var backend = LocalBackend.open(directory);
                var host =
                        DurableRuntime.builder()
                                .backend(backend)
                                .definition("agent", "v1", "1")
                                .build();
                var server = new WebFluxTestServer();
                var access =
                        DurableRuntime.builder()
                                .transport(new DurableHttp(server.uri("/api")))
                                .build()) {
            var checked = new AtomicReference<DurableHttpApi.Scope>();
            var policy =
                    DurableHttpApi.Authorizer.<ServerRequest>scoped(
                            (request, scope) -> {
                                checked.set(scope);
                                if ("other".equals(scope.userId())
                                        || "listTurnsBefore".equals(scope.operation()))
                                    throw new SecurityException();
                            });
            server.add(new DurableWebFlux().operations("/api", host, policy));

            var key = new SessionKey("tenant", "owned");
            var session = access.createSession(key, "agent", DurableJson.value(null), "alice");
            assertEquals("alice", checked.get().userId());
            assertEquals(key, checked.get().session());
            assertEquals("alice", session.view().userId());

            var denied = new SessionQuery("tenant", "other", null, 10);
            assertEquals(
                    DurableException.Code.INVALID,
                    assertThrows(DurableException.class, () -> access.listSessions(denied)).code());
            assertEquals("tenant", checked.get().namespace());
            assertEquals("other", checked.get().userId());
            assertNull(checked.get().session());
            assertEquals(1, access.listSessions("tenant", null, 10).items().size());
            assertNull(checked.get().userId());

            assertEquals(
                    DurableException.Code.INVALID,
                    assertThrows(DurableException.class, () -> session.listTurnsBefore(null, 10))
                            .code());
            assertEquals("listTurnsBefore", checked.get().operation());
            assertEquals(key, checked.get().session());
            assertNull(checked.get().threadId());
            var child = session.createThread("child", "agent");
            assertEquals(
                    DurableException.Code.INVALID,
                    assertThrows(DurableException.class, () -> child.listTurnsBefore(null, 10))
                            .code());
            assertEquals("listTurnsBefore", checked.get().operation());
            assertEquals(key, checked.get().session());
            assertEquals("child", checked.get().threadId());
        }
    }

    @Test
    void authorizesNamespaceListingsAndBothForkScopesBeforeAccess() throws Exception {
        try (var backend = LocalBackend.open(directory);
                var host =
                        DurableRuntime.builder()
                                .backend(backend)
                                .definition("agent", "v1", "1")
                                .checkpoints(
                                        "agent",
                                        (storage, request) ->
                                                storage.restore(
                                                        new Restoration(
                                                                request.requestId(),
                                                                request.expectedPosition(),
                                                                request.target(),
                                                                DurableJson.value("baseline"),
                                                                List.of(),
                                                                List.of(),
                                                                request.createSession())))
                                .build()) {
            var server = new WebFluxTestServer();
            List<String> checked = Collections.synchronizedList(new ArrayList<>());
            server.add(
                    new DurableWebFlux()
                            .operations(
                                    "/api",
                                    host,
                                    (e, op, namespace, key) -> {
                                        checked.add(
                                                op
                                                        + ":"
                                                        + namespace
                                                        + ":"
                                                        + (key == null ? "" : key.sessionId()));
                                        if (namespace != null && !namespace.equals("allowed"))
                                            throw new SecurityException();
                                        if ("forkTarget".equals(op)
                                                || ("createSession".equals(op)
                                                        && "sealed".equals(key.sessionId())))
                                            throw new SecurityException();
                                    }));
            try (var access =
                    DurableRuntime.builder()
                            .transport(new DurableHttp(server.uri("/api")))
                            .build()) {
                var session = access.createSession(new SessionKey("allowed", "source"), "agent");
                assertEquals(1, access.listSessions("allowed", null, 10).items().size());
                assertThrows(DurableException.class, () -> access.listSessions("denied", null, 10));
                assertThrows(
                        DurableException.class,
                        () ->
                                session.mainThread()
                                        .fork(
                                                1,
                                                new ThreadKey(
                                                        new SessionKey("allowed", "target"),
                                                        "main"),
                                                "fork"));
                assertTrue(checked.contains("listSessions:denied:"));
                assertTrue(checked.contains("fork:allowed:source"));
                assertTrue(checked.contains("forkTarget:allowed:target"));
                var sealed = new SessionKey("allowed", "sealed");
                assertThrows(
                        DurableException.class,
                        () -> session.mainThread().forkSession(1, sealed, "sealed"));
                assertTrue(checked.contains("forkSession:allowed:source"));
                assertTrue(checked.contains("createSession:allowed:sealed"));
                assertEquals(
                        DurableException.Code.NOT_FOUND,
                        assertThrows(DurableException.class, () -> backend.session(sealed)).code());
                var newKey = new SessionKey("allowed", "independent");
                assertEquals(newKey, session.mainThread().forkSession(1, newKey, "create").key());
                assertTrue(checked.contains("createSession:allowed:independent"));
                assertEquals(
                        DurableJson.value("baseline"),
                        backend.checkpoint(new ThreadKey(newKey, "main"), 1).checkpoint());
                assertEquals(
                        DurableException.Code.NOT_FOUND,
                        assertThrows(
                                        DurableException.class,
                                        () -> backend.session(new SessionKey("allowed", "target")))
                                .code());
            } finally {
                server.close();
            }
        }
    }

    @Test
    void lostSubmitReplyCanBeRetriedWithoutDuplicateAdmissionOrHistory() throws Exception {
        try (var backend = LocalBackend.open(directory);
                var host =
                        DurableRuntime.builder()
                                .backend(backend)
                                .definition("agent", "v1", "1")
                                .build()) {
            var key = new SessionKey("tenant", "lost-reply");
            host.createSession(key, "agent");
            var server = new WebFluxTestServer();
            var drop = new AtomicBoolean(true);
            var routes =
                    new DurableWebFlux().operations("/api", host, (request, op, ns, session) -> {});
            server.add(
                    routes.filter(
                            (request, next) ->
                                    request.bodyToMono(byte[].class)
                                            .flatMap(
                                                    bytes -> {
                                                        var envelope =
                                                                DurableJson.parse(
                                                                        new String(
                                                                                bytes,
                                                                                StandardCharsets
                                                                                        .UTF_8));
                                                        var forwarded =
                                                                ServerRequest.from(request)
                                                                        .body(
                                                                                Flux.just(
                                                                                        DefaultDataBufferFactory
                                                                                                .sharedInstance
                                                                                                .wrap(
                                                                                                        bytes)))
                                                                        .build();
                                                        return next.handle(forwarded)
                                                                .flatMap(
                                                                        response ->
                                                                                "submit"
                                                                                                        .equals(
                                                                                                                envelope.path(
                                                                                                                                "operation")
                                                                                                                        .asText())
                                                                                                && drop
                                                                                                        .get()
                                                                                        ? ServerResponse
                                                                                                .status(
                                                                                                        503)
                                                                                                .build()
                                                                                        : Mono.just(
                                                                                                response));
                                                    })));
            try (var access =
                    DurableRuntime.builder()
                            .transport(new DurableHttp(server.uri("/api")))
                            .build()) {
                var session = access.getSession(key);
                assertEquals(
                        DurableException.Code.UNAVAILABLE,
                        assertThrows(
                                        DurableException.class,
                                        () -> session.submit("request", "hello"))
                                .code());
                String original =
                        backend.admission(new ThreadKey(key, "main"), "request")
                                .orElseThrow()
                                .turnId();
                drop.set(false);
                assertEquals(original, session.submit("request", "hello").turnId());
                assertEquals(1, session.listTurns(null, 10).items().size());
                assertEquals(1, session.history(null, 10).items().size());
            } finally {
                server.close();
            }
        }
    }
}
