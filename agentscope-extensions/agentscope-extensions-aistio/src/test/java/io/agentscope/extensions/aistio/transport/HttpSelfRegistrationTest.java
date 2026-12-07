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
package io.agentscope.extensions.aistio.transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class HttpSelfRegistrationTest {

    private static final String DURABLE_ID = "50b14458-e59b-4f53-bf51-bb96b7e4a1af";

    private static final String REGISTERED =
            "{\"agent\":{\"id\":\"11111111-1111-1111-1111-111111111111\"},"
                    + "\"binding\":{\"id\":\"22222222-2222-2222-2222-222222222222\"},"
                    + "\"instance\":{\"id\":\""
                    + DURABLE_ID
                    + "\",\"generation\":7},"
                    + "\"registrationCredential\":\"asreg_test\"}";

    private static final String HEARTBEAT_OK = "{\"generation\":7,\"status\":\"ok\"}";

    @Test
    void registrationUsesTenantAndDurableIdentityForHeartbeatAndDelete() throws Exception {
        CountDownLatch heartbeat = new CountDownLatch(1);
        CountDownLatch deleted = new CountDownLatch(1);
        AtomicReference<JsonNode> registrationBody = new AtomicReference<>();
        AtomicReference<JsonNode> heartbeatBody = new AtomicReference<>();
        AtomicReference<JsonNode> deleteBody = new AtomicReference<>();
        AtomicReference<String> authHeader = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/api/v1/agent-registrations",
                exchange -> {
                    authHeader.set(
                            exchange.getRequestHeaders().getFirst("X-Builder-Internal-Token"));
                    registrationBody.set(readJson(exchange));
                    respond(exchange, 201, REGISTERED);
                });
        server.createContext(
                "/api/v1/dataplanes/" + DURABLE_ID + "/heartbeat",
                exchange -> {
                    heartbeatBody.set(readJson(exchange));
                    heartbeat.countDown();
                    respond(exchange, 200, HEARTBEAT_OK);
                });
        server.createContext(
                "/api/v1/dataplanes/" + DURABLE_ID,
                exchange -> {
                    deleteBody.set(readJson(exchange));
                    deleted.countDown();
                    respond(exchange, 204, "");
                });
        server.start();

        try (HttpSelfRegistration registration = registration(server)) {
            registration.start();
            assertTrue(heartbeat.await(Duration.ofSeconds(2).toMillis(), TimeUnit.MILLISECONDS));

            assertEquals("tenant-a", registrationBody.get().path("tenant").asText());
            assertEquals("namespace-a", registrationBody.get().path("namespace").asText());
            assertEquals(
                    "runtime-instance-key", registrationBody.get().path("instanceKey").asText());
            assertEquals("reviewer", registrationBody.get().path("agentKey").asText());
            assertEquals("secret-token", authHeader.get());
            assertEquals(7, heartbeatBody.get().path("generation").asLong());
        } finally {
            assertTrue(deleted.await(Duration.ofSeconds(2).toMillis(), TimeUnit.MILLISECONDS));
            server.stop(0);
        }
        assertEquals(7, deleteBody.get().path("generation").asLong());
    }

    @Test
    void aHeartbeatInterruptedByCloseDoesNotRegisterTheInstanceAgain() throws Exception {
        CountDownLatch heartbeatAnswered = new CountDownLatch(1);
        CountDownLatch heartbeatHeld = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch deleted = new CountDownLatch(1);
        AtomicInteger registrations = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // A held response must not keep the server from answering the DELETE.
        ExecutorService handlers = Executors.newCachedThreadPool();
        server.setExecutor(handlers);
        server.createContext(
                "/api/v1/agent-registrations",
                exchange -> {
                    registrations.incrementAndGet();
                    respond(exchange, 201, REGISTERED);
                });
        server.createContext(
                "/api/v1/dataplanes/" + DURABLE_ID + "/heartbeat",
                exchange -> {
                    readJson(exchange);
                    if (heartbeatAnswered.getCount() > 0) {
                        heartbeatAnswered.countDown();
                        respond(exchange, 200, HEARTBEAT_OK);
                        return;
                    }
                    // Keep every later request on the wire until close() has interrupted it.
                    heartbeatHeld.countDown();
                    awaitRelease(release);
                    respondQuietly(exchange, 200, HEARTBEAT_OK);
                });
        server.createContext(
                "/api/v1/dataplanes/" + DURABLE_ID,
                exchange -> {
                    readJson(exchange);
                    deleted.countDown();
                    respond(exchange, 204, "");
                });
        server.start();

        HttpSelfRegistration registration = registration(server);
        registration.start();
        Thread closing = new Thread(registration::close, "closing");
        try {
            assertTrue(
                    heartbeatAnswered.await(10, TimeUnit.SECONDS), "the first heartbeat must pass");
            assertTrue(
                    heartbeatHeld.await(10, TimeUnit.SECONDS), "a heartbeat must be on the wire");
            closing.start();
            closing.join(TimeUnit.SECONDS.toMillis(10));
            assertFalse(closing.isAlive(), "close() must return");
        } finally {
            release.countDown();
            registration.close();
            server.stop(0);
            handlers.shutdownNow();
        }
        assertTrue(deleted.await(2, TimeUnit.SECONDS), "the instance must be deregistered");
        assertEquals(
                1,
                registrations.get(),
                "a heartbeat interrupted by close() must not register the instance again");
    }

    @Test
    void closeDeregistersWhileAFailedHeartbeatIsReRegistering() throws Exception {
        CountDownLatch firstHeartbeat = new CountDownLatch(1);
        CountDownLatch reRegistering = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch oldDeleted = new CountDownLatch(1);
        CountDownLatch newDeleted = new CountDownLatch(1);
        AtomicInteger registrations = new AtomicInteger();
        AtomicInteger heartbeats = new AtomicInteger();
        AtomicReference<JsonNode> oldDeleteBody = new AtomicReference<>();
        AtomicReference<JsonNode> newDeleteBody = new AtomicReference<>();
        String secondDurableId = DURABLE_ID + "-b";
        List<String> unmatched = Collections.synchronizedList(new ArrayList<>());
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService handlers = Executors.newCachedThreadPool();
        server.setExecutor(handlers);
        server.createContext(
                "/api/v1/agent-registrations",
                exchange -> {
                    if (registrations.incrementAndGet() > 1) {
                        // Hold the response of the re-registration — it runs on the heartbeat
                        // scheduler thread and is in flight while close() runs.
                        reRegistering.countDown();
                        awaitRelease(release);
                        respondQuietly(
                                exchange,
                                201,
                                REGISTERED
                                        .replace(DURABLE_ID, secondDurableId)
                                        .replace("\"generation\":7", "\"generation\":8"));
                        return;
                    }
                    respondQuietly(exchange, 201, REGISTERED);
                });
        server.createContext(
                "/api/v1/dataplanes/" + DURABLE_ID + "/heartbeat",
                exchange -> {
                    readJson(exchange);
                    if (heartbeats.incrementAndGet() == 1) {
                        firstHeartbeat.countDown();
                        respond(exchange, 200, HEARTBEAT_OK);
                        return;
                    }
                    // No response at all: the heartbeat fails, and re-registers.
                    exchange.close();
                });
        server.createContext(
                "/api/v1/dataplanes/" + DURABLE_ID,
                exchange -> {
                    oldDeleteBody.set(readJson(exchange));
                    oldDeleted.countDown();
                    respond(exchange, 204, "");
                });
        server.createContext(
                "/api/v1/dataplanes/" + secondDurableId,
                exchange -> {
                    newDeleteBody.set(readJson(exchange));
                    newDeleted.countDown();
                    respond(exchange, 204, "");
                });
        recordUnmatched(server, unmatched);
        server.start();

        HttpSelfRegistration registration = registration(server);
        registration.start();
        Thread closing = new Thread(registration::close, "closing");
        try {
            assertTrue(firstHeartbeat.await(10, TimeUnit.SECONDS));
            assertTrue(
                    reRegistering.await(10, TimeUnit.SECONDS),
                    "the failed heartbeat must be inside its re-registration");
            closing.start();
            // close() now waits for the in-flight re-registration instead of interrupting it.
            Thread.sleep(300);
            assertTrue(closing.isAlive(), "close() must wait for the in-flight registration");
        } finally {
            release.countDown();
            registration.close();
            closing.join(TimeUnit.SECONDS.toMillis(10));
            server.stop(0);
            handlers.shutdownNow();
        }
        assertTrue(
                newDeleted.await(5, TimeUnit.SECONDS),
                "the re-registration must be withdrawn by the worker that made it");
        assertTrue(
                oldDeleted.await(5, TimeUnit.SECONDS),
                "close() must deregister the original registration");
        assertEquals(8, newDeleteBody.get().path("generation").asLong());
        assertEquals(7, oldDeleteBody.get().path("generation").asLong());
        assertEquals(
                2, registrations.get(), "one re-registration before close(), and none after it");
        assertFalse(closing.isAlive(), "close() must return once the reconcile has finished");
        // The second close, in the finally block, had no id left: it must send nothing.
        assertTrue(unmatched.isEmpty(), "a repeated close must not send anything: " + unmatched);
    }

    @Test
    void aCloseRacingTheInitialRegistration_handoffIsSafe() throws Exception {
        // close() completing while the initial registration is still finishing must leave
        // start() on a path that neither throws (the scheduling step is ordered against the
        // shutdown) nor orphans the registration: it is withdrawn by the worker, and no
        // heartbeat may survive the close (review of #4542, post-registration handoff).
        CountDownLatch arrived = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch withdrawn = new CountDownLatch(1);
        AtomicInteger registrations = new AtomicInteger();
        AtomicInteger deletions = new AtomicInteger();
        AtomicInteger heartbeats = new AtomicInteger();
        AtomicReference<Throwable> startFailure = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService handlers = Executors.newCachedThreadPool();
        server.setExecutor(handlers);
        server.createContext(
                "/api/v1/agent-registrations",
                exchange -> {
                    registrations.incrementAndGet();
                    readJson(exchange);
                    arrived.countDown();
                    awaitRelease(release);
                    respondQuietly(exchange, 201, REGISTERED);
                });
        server.createContext(
                "/api/v1/dataplanes/" + DURABLE_ID + "/heartbeat",
                exchange -> {
                    readJson(exchange);
                    heartbeats.incrementAndGet();
                    respondQuietly(exchange, 200, HEARTBEAT_OK);
                });
        server.createContext(
                "/api/v1/dataplanes/" + DURABLE_ID,
                exchange -> {
                    readJson(exchange);
                    deletions.incrementAndGet();
                    withdrawn.countDown();
                    respond(exchange, 204, "");
                });
        server.start();

        HttpSelfRegistration registration = registration(server);
        Thread starting =
                new Thread(
                        () -> {
                            try {
                                registration.start();
                            } catch (Throwable t) {
                                startFailure.set(t);
                            }
                        },
                        "starting");
        starting.start();
        Thread closing = new Thread(registration::close, "closing");
        try {
            assertTrue(arrived.await(10, TimeUnit.SECONDS), "the registration must be in flight");
            closing.start();
        } finally {
            release.countDown();
            registration.close();
            starting.join(TimeUnit.SECONDS.toMillis(10));
            closing.join(TimeUnit.SECONDS.toMillis(15));
            server.stop(0);
            handlers.shutdownNow();
        }
        assertTrue(withdrawn.await(5, TimeUnit.SECONDS), "the registration must be withdrawn");
        assertTrue(
                heartbeats.get() <= 1,
                "at most the one scheduled heartbeat may run during the shutdown, got "
                        + heartbeats.get());
        assertEquals(
                1, deletions.get(), "the withdrawn registration is the only delete that is sent");
        assertEquals(1, registrations.get(), "the withdrawn registration is never retried");
        assertNull(startFailure.get(), "start() must not throw while close() races it");
    }

    @Test
    void startAfterCloseRegistersTheInstanceAgain() throws Exception {
        CountDownLatch registrations = new CountDownLatch(2);
        CountDownLatch deletions = new CountDownLatch(2);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/api/v1/agent-registrations",
                exchange -> {
                    registrations.countDown();
                    respond(exchange, 201, REGISTERED);
                });
        server.createContext(
                "/api/v1/dataplanes/" + DURABLE_ID,
                exchange -> {
                    readJson(exchange);
                    deletions.countDown();
                    respond(exchange, 204, "");
                });
        server.start();

        HttpSelfRegistration registration = registration(server);
        registration.start();
        registration.close();
        registration.start();
        try {
            assertTrue(
                    registrations.await(10, TimeUnit.SECONDS),
                    "the second start() must register the instance again");
        } finally {
            registration.close();
            server.stop(0);
        }
        assertTrue(deletions.await(2, TimeUnit.SECONDS), "each registration is deregistered");
    }

    @Test
    void closeOfAnInstanceThatNeverRegisteredSendsNothing() throws Exception {
        CountDownLatch firstAttempt = new CountDownLatch(1);
        List<String> unmatched = Collections.synchronizedList(new ArrayList<>());
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/api/v1/agent-registrations",
                exchange -> {
                    readJson(exchange);
                    firstAttempt.countDown();
                    respond(exchange, 503, "{\"error\":\"unavailable\"}");
                });
        recordUnmatched(server, unmatched);
        server.start();

        HttpSelfRegistration registration = registration(server);
        registration.start();
        try {
            assertTrue(firstAttempt.await(10, TimeUnit.SECONDS), "registration must be tried");
            registration.close();
        } finally {
            registration.close();
            server.stop(0);
        }
        assertTrue(
                unmatched.isEmpty(),
                "nothing is deregistered for an instance that never registered: " + unmatched);
    }

    @Test
    void aRegistrationInFlightDuringCloseWithdrawsItself() throws Exception {
        CountDownLatch arrived = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch withdrawn = new CountDownLatch(1);
        AtomicInteger registrations = new AtomicInteger();
        AtomicInteger deletions = new AtomicInteger();
        AtomicReference<Throwable> startFailure = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService handlers = Executors.newCachedThreadPool();
        server.setExecutor(handlers);
        server.createContext(
                "/api/v1/agent-registrations",
                exchange -> {
                    registrations.incrementAndGet();
                    readJson(exchange);
                    arrived.countDown();
                    // Hold the response: the registration is in flight while close() runs.
                    awaitRelease(release);
                    respondQuietly(exchange, 201, REGISTERED);
                });
        server.createContext(
                "/api/v1/dataplanes/" + DURABLE_ID,
                exchange -> {
                    readJson(exchange);
                    deletions.incrementAndGet();
                    withdrawn.countDown();
                    respond(exchange, 204, "");
                });
        server.start();

        HttpSelfRegistration registration = registration(server);
        Thread starting =
                new Thread(
                        () -> {
                            try {
                                registration.start();
                            } catch (Throwable t) {
                                startFailure.set(t);
                            }
                        },
                        "starting");
        starting.start();
        Thread closing = new Thread(registration::close, "closing");
        try {
            assertTrue(arrived.await(10, TimeUnit.SECONDS), "the registration must be in flight");
            closing.start();
            // close() waits for the in-flight registration to finish instead of interrupting it.
            Thread.sleep(300);
            assertTrue(closing.isAlive(), "close() must wait for the in-flight registration");
            assertEquals(0, deletions.get(), "nothing is deleted before anything is published");
        } finally {
            release.countDown();
            registration.close();
            starting.join(TimeUnit.SECONDS.toMillis(10));
            closing.join(TimeUnit.SECONDS.toMillis(10));
            server.stop(0);
            handlers.shutdownNow();
        }
        assertTrue(
                withdrawn.await(5, TimeUnit.SECONDS),
                "the registration that completed after close() must withdraw itself");
        assertEquals(
                1, deletions.get(), "the withdrawn registration is the only delete that is sent");
        assertEquals(1, registrations.get(), "the withdrawn registration is never retried");
        assertFalse(closing.isAlive(), "close() must return once the reconcile has finished");
        assertNull(startFailure.get(), "start() must survive the close() that raced it");
        assertNull(registration.identity(), "an abandoned registration publishes no identity");
    }

    @Test
    void aFailedWithdrawDoesNotDisturbTheShutdown() throws Exception {
        CountDownLatch arrived = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch withdrawn = new CountDownLatch(1);
        AtomicInteger registrations = new AtomicInteger();
        AtomicReference<Throwable> startFailure = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService handlers = Executors.newCachedThreadPool();
        server.setExecutor(handlers);
        server.createContext(
                "/api/v1/agent-registrations",
                exchange -> {
                    registrations.incrementAndGet();
                    readJson(exchange);
                    arrived.countDown();
                    awaitRelease(release);
                    respondQuietly(exchange, 201, REGISTERED);
                });
        server.createContext(
                "/api/v1/dataplanes/" + DURABLE_ID,
                exchange -> {
                    readJson(exchange);
                    withdrawn.countDown();
                    // No response: the withdraw fails, and close() must not care.
                    exchange.close();
                });
        server.start();

        HttpSelfRegistration registration = registration(server);
        Thread starting =
                new Thread(
                        () -> {
                            try {
                                registration.start();
                            } catch (Throwable t) {
                                startFailure.set(t);
                            }
                        },
                        "starting");
        starting.start();
        Thread closing = new Thread(registration::close, "closing");
        try {
            assertTrue(arrived.await(10, TimeUnit.SECONDS));
            closing.start();
            Thread.sleep(300);
            assertTrue(closing.isAlive(), "close() must wait for the in-flight registration");
        } finally {
            release.countDown();
            registration.close();
            starting.join(TimeUnit.SECONDS.toMillis(10));
            closing.join(TimeUnit.SECONDS.toMillis(10));
            server.stop(0);
            handlers.shutdownNow();
        }
        assertTrue(
                withdrawn.await(5, TimeUnit.SECONDS),
                "the withdraw attempt was made despite failing");
        assertEquals(1, registrations.get());
        assertFalse(closing.isAlive(), "close() must return once the reconcile has finished");
        assertNull(startFailure.get(), "start() must survive the close() that raced it");
        assertNull(registration.identity(), "an abandoned registration publishes no identity");
    }

    /** Answers every request that matches no other context with 404, and records its path. */
    private static void recordUnmatched(HttpServer server, List<String> unmatched) {
        server.createContext(
                "/",
                exchange -> {
                    unmatched.add(exchange.getRequestURI().getPath());
                    respond(exchange, 404, "{}");
                });
    }

    private static HttpSelfRegistration registration(HttpServer server) {
        return new HttpSelfRegistration(
                "http://127.0.0.1:" + server.getAddress().getPort(),
                "secret-token",
                "",
                "reviewer",
                "tenant-a",
                "namespace-a",
                "runtime-instance-key",
                "http://127.0.0.1:9191",
                "agentscope-java",
                "agentscope",
                3,
                List.of("sessions"),
                20);
    }

    private static void awaitRelease(CountDownLatch release) {
        try {
            release.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static JsonNode readJson(HttpExchange exchange) throws IOException {
        byte[] bytes = exchange.getRequestBody().readAllBytes();
        if (bytes.length == 0) {
            return ControlPlaneHttpClient.mapper().createObjectNode();
        }
        return ControlPlaneHttpClient.mapper().readTree(bytes);
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, status == 204 ? -1 : bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }

    /** For a response that may find the client gone: the request was interrupted meanwhile. */
    private static void respondQuietly(HttpExchange exchange, int status, String body) {
        try {
            respond(exchange, status, body);
        } catch (IOException ignored) {
            // The client gave up on the request; nothing to answer.
        }
    }
}
