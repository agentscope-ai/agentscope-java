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
package io.agentscope.examples.chat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.Snapshot;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.config.DelegatingWebFluxConfiguration;
import reactor.util.context.Context;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ChatControllerTest {
    @TempDir Path workspace;
    @TempDir Path stateHome;
    private String previousStateHome;

    @BeforeEach
    void isolateLegacyState() {
        previousStateHome = System.getProperty("agentscope.state.home");
        System.setProperty("agentscope.state.home", stateHome.toString());
    }

    @AfterEach
    void restoreLegacyStateHome() {
        if (previousStateHome == null) System.clearProperty("agentscope.state.home");
        else System.setProperty("agentscope.state.home", previousStateHome);
    }

    @Test
    void httpUsesExplicitCreationAndTargetedIdempotentControls() throws Exception {
        try (var sessions =
                new ChatSessions(
                        workspace,
                        new DemoChatModel(Duration.ofMillis(2), Duration.ofMillis(10)))) {
            var web = webClient(new ChatController(sessions));
            web.get().uri("/api/sessions/conversation").exchange().expectStatus().isNotFound();
            assertTrue(sessions.list().isEmpty());
            web.post().uri("/api/sessions/conversation").exchange().expectStatus().isOk();
            var body = Map.of("requestId", "submit", "message", "/ask preference");
            var first =
                    web.post()
                            .uri("/api/sessions/conversation/turns")
                            .bodyValue(body)
                            .exchange()
                            .expectStatus()
                            .isOk()
                            .expectBody()
                            .returnResult()
                            .getResponseBody();
            String turn =
                    DurableJson.parse(new String(first, StandardCharsets.UTF_8))
                            .path("turnId")
                            .asText();
            web.post()
                    .uri("/api/sessions/conversation/turns")
                    .bodyValue(body)
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.turnId")
                    .isEqualTo(turn);
            ChatSessionsTest.await(
                    sessions, s -> ChatSessionsTest.status(s, turn) == TurnStatus.WAITING);
            String target = "/api/sessions/conversation/turns/" + turn;
            web.post()
                    .uri(target + "/pause")
                    .bodyValue(Map.of("requestId", "pause"))
                    .exchange()
                    .expectStatus()
                    .isOk();
            var paused =
                    ChatSessionsTest.await(
                            sessions, s -> ChatSessionsTest.status(s, turn) == TurnStatus.PAUSED);
            web.post()
                    .uri(target + "/resume")
                    .bodyValue(Map.of("requestId", "invalid"))
                    .exchange()
                    .expectStatus()
                    .isBadRequest();
            web.post()
                    .uri(target + "/resume")
                    .bodyValue(
                            Map.of(
                                    "requestId",
                                    "stale",
                                    "expectedRevision",
                                    paused.turns().get(0).revision() - 1))
                    .exchange()
                    .expectStatus()
                    .isEqualTo(409);
            web.post()
                    .uri(target + "/cancel")
                    .bodyValue(Map.of("requestId", "cancel"))
                    .exchange()
                    .expectStatus()
                    .isOk();
            ChatSessionsTest.await(
                    sessions, s -> ChatSessionsTest.status(s, turn) == TurnStatus.CANCELLED);
            web.get()
                    .uri(target + "/runs")
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.items.length()")
                    .isEqualTo(1);
        }
    }

    @Test
    void configuredAccountsProtectReadsAndRequireCsrfForWrites() {
        String password = UUID.randomUUID().toString();
        try (var host = new ChatSessions(workspace, new DemoChatModel());
                var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment()
                    .getPropertySources()
                    .addFirst(
                            new MapPropertySource(
                                    "test", Map.of("chat.users", "alice:" + password)));
            context.register(DelegatingWebFluxConfiguration.class, ChatApplication.Accounts.class);
            context.registerBean(ChatController.class, () -> new ChatController(host));
            context.refresh();
            var web = WebTestClient.bindToApplicationContext(context).build();
            web.get()
                    .uri("/api/sessions")
                    .accept(MediaType.APPLICATION_JSON)
                    .exchange()
                    .expectStatus()
                    .isUnauthorized();
            var alice =
                    web.mutate()
                            .defaultHeaders(headers -> headers.setBasicAuth("alice", password))
                            .build();
            alice.get()
                    .uri("/api/identity")
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.user")
                    .isEqualTo("alice")
                    .jsonPath("$.token")
                    .isNotEmpty();
            alice.post().uri("/api/sessions/conversation").exchange().expectStatus().isForbidden();
        }
    }

    private static Context signedIn(String name) {
        return ReactiveSecurityContextHolder.withAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(name, null, List.of()));
    }

    @Test
    void eachAccountOwnsItsSessionListAndCanReuseAnotherAccountsSessionId() throws Exception {
        try (var host = new ChatSessions(workspace, new DemoChatModel())) {
            var api = new ChatController(host);
            var alice = signedIn("alice");
            var bob = signedIn("bob");
            api.create("conversation").contextWrite(alice).block();
            assertTrue(api.list().contextWrite(alice).block().contains("conversation"));
            assertFalse(api.list().contextWrite(bob).block().contains("conversation"));
            api.create("conversation").contextWrite(bob).block();
            api.submit("conversation", new ChatController.InputRequest("req", "alice-only"))
                    .contextWrite(alice)
                    .block();
            assertTrue(
                    api.snapshot("conversation")
                            .contextWrite(alice)
                            .block()
                            .contains("alice-only"));
            assertFalse(
                    api.snapshot("conversation").contextWrite(bob).block().contains("alice-only"));
            assertTrue(host.list().isEmpty());
            ChatSessionsTest.await(
                    host.forUser("alice"),
                    view ->
                            view.turns().stream()
                                    .anyMatch(turn -> turn.status() == TurnStatus.SUCCEEDED));
        }
    }

    @Test
    void twoDevicesReceiveTheSameCommittedEventAndCanResumeIndependently() throws Exception {
        try (var host = new ChatSessions(workspace, new DemoChatModel())) {
            var api = new ChatController(host);
            var user = signedIn("owner");
            api.create("conversation").contextWrite(user).block();
            String cursor =
                    DurableJson.parse(api.snapshot("conversation").contextWrite(user).block())
                            .path("cursor")
                            .asText();
            var connected = new CountDownLatch(2);
            var stream =
                    api.stream("conversation", cursor, null)
                            .doOnNext(
                                    event -> {
                                        if ("connected".equals(event.comment()))
                                            connected.countDown();
                                    })
                            .contextWrite(user);
            var first = stream.filter(event -> "committed".equals(event.event())).next().toFuture();
            var second =
                    stream.filter(event -> "committed".equals(event.event())).next().toFuture();
            var preview =
                    stream.filter(event -> "message-delta".equals(event.event())).next().toFuture();
            assertTrue(connected.await(10, TimeUnit.SECONDS));
            api.submit("conversation", new ChatController.InputRequest("send", "hello"))
                    .contextWrite(user)
                    .block();
            var event = first.get(10, TimeUnit.SECONDS);
            assertEquals(event.id(), second.get(10, TimeUnit.SECONDS).id());
            var resumed =
                    api.stream("conversation", cursor, event.id())
                            .filter(value -> "committed".equals(value.event()))
                            .next()
                            .contextWrite(user)
                            .block(Duration.ofSeconds(10));
            assertNotNull(resumed);
            assertFalse(event.id().equals(resumed.id()));
            var delta = preview.get(15, TimeUnit.SECONDS);
            assertNull(delta.id());
            assertFalse(
                    DurableJson.parse(delta.data()).path("data").path("text").asText().isEmpty());
            ChatSessionsTest.await(
                    host.forUser("owner"),
                    view ->
                            view.turns().stream()
                                    .anyMatch(turn -> turn.status() == TurnStatus.SUCCEEDED));
        }
    }

    @Test
    void expiredSseCursorResynchronizesWithPublicSnapshot() throws Exception {
        try (var sessions = new ChatSessions(workspace, new DemoChatModel())) {
            sessions.create("conversation");
            String oldCursor = sessions.snapshot("conversation").cursor();
            String turn = sessions.submit("conversation", "submit", "hello").turnId();
            var done =
                    ChatSessionsTest.await(
                            sessions,
                            view -> ChatSessionsTest.status(view, turn) == TurnStatus.SUCCEEDED);
            // Administrative retention is outside the application API; use the local store fixture.
            try (var retention = LocalBackend.open(workspace.resolve("durable"))) {
                retention.pruneEvents(new SessionKey("local-user", "conversation"), done.cursor());
            }
            var reset =
                    new ChatController(sessions)
                            .stream("conversation", oldCursor, null)
                                    .next()
                                    .block(Duration.ofSeconds(5));
            assertNotNull(reset);
            assertEquals("reset", reset.event());
            assertEquals(done.cursor(), reset.id());
            assertEquals(
                    done, DurableJson.convert(DurableJson.parse(reset.data()), Snapshot.class));
        }
    }

    @Test
    void sseUsesReconnectHeaderAndDisconnectDoesNotCancelTask() throws Exception {
        try (var sessions =
                new ChatSessions(
                        workspace,
                        new DemoChatModel(Duration.ofMillis(3), Duration.ofMillis(10)))) {
            sessions.create("conversation");
            String cursor = sessions.snapshot("conversation").cursor();
            String turn = sessions.submit("conversation", "submit", "/slow stream").turnId();
            var controller = new ChatController(sessions);
            var event =
                    controller.stream("conversation", "invalid-url-cursor", cursor)
                            .filter(value -> "committed".equals(value.event()))
                            .next()
                            .block(Duration.ofSeconds(10));
            assertNotNull(event);
            var payload = DurableJson.parse(event.data());
            assertEquals(event.id(), payload.path("cursor").asText());
            assertEquals(turn, payload.path("turnId").asText());
            ChatSessionsTest.await(
                    sessions, s -> ChatSessionsTest.status(s, turn) == TurnStatus.SUCCEEDED);
            var web = webClient(controller);
            web.get()
                    .uri("/api/sessions/conversation/events?after=invalid")
                    .accept(MediaType.APPLICATION_JSON)
                    .exchange()
                    .expectStatus()
                    .isBadRequest();
        }
    }

    @Test
    void toolOutputPreviewIsDeliveredWithoutAdvancingTheSessionCursor() throws Exception {
        try (var sessions =
                new ChatSessions(
                        workspace.resolve("preview"),
                        new DemoChatModel(Duration.ofMillis(3), Duration.ofMillis(150)))) {
            sessions.create("conversation");
            String cursor = sessions.snapshot("conversation").cursor();
            var controller = new ChatController(sessions);
            var preview =
                    controller.stream("conversation", cursor, null)
                            .filter(event -> "tool-output".equals(event.event()))
                            .next()
                            .toFuture();
            var turn = sessions.submit("conversation", "submit", "/slow stream");
            var event = preview.get(10, TimeUnit.SECONDS);
            var delta = DurableJson.parse(event.data());
            assertNull(event.id());
            assertEquals(turn.turnId(), delta.path("turnId").asText());
            assertEquals("TOOL_OUTPUT", delta.path("deltaType").asText());
            assertFalse(delta.path("data").path("data").asText().isBlank());
        }
    }

    /**
     * Every exchange that reaches the store borrows a SQLite connection with {@code
     * busy_timeout}=10s and commits its writes durably, so WebTestClient's default 5s response
     * timeout is below the store's own budget: #4481 (2026-11-28, windows-latest) crossed it on the
     * idempotent replay, 6.61s for the test against 1.45-6.00s when green on windows-latest
     * (0.45-2.30s on ubuntu).
     */
    private static WebTestClient webClient(ChatController controller) {
        return WebTestClient.bindToController(controller)
                .configureClient()
                .responseTimeout(Duration.ofSeconds(15))
                .build();
    }
}
