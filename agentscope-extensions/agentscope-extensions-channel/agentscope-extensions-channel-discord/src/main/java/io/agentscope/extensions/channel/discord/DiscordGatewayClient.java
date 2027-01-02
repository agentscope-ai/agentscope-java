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
package io.agentscope.extensions.channel.discord;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;

/**
 * Single-shard JSON Gateway v10 client. Control frames and heartbeats are handled independently
 * of agent turns; no blocking network or agent work is run on its control scheduler.
 */
final class DiscordGatewayClient {
    private static final Logger log = LoggerFactory.getLogger(DiscordGatewayClient.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    // GUILD_MESSAGES, DIRECT_MESSAGES, and MESSAGE_CONTENT.
    private static final int INTENTS = (1 << 9) | (1 << 12) | (1 << 15);
    private static final int MAX_FRAME_CHARS = 4 * 1024 * 1024;
    private final DiscordRestClient rest;
    private final Supplier<String> token;
    private Run run;

    DiscordGatewayClient(DiscordRestClient rest, Supplier<String> token) {
        this.rest = rest;
        this.token = token;
    }

    synchronized void start(BiConsumer<JsonNode, String> messageConsumer) {
        if (run != null && !run.stopped.get()) {
            return;
        }
        run = new Run(messageConsumer);
        run.execute(run::connect);
    }

    synchronized void stop() {
        if (run != null) {
            run.stop();
            run = null;
        }
    }

    private final class Run {
        // All protocol state except the stopped flag and connection references belongs to this
        // single control scheduler. Each start creates a new run so old callbacks cannot restart
        // it.
        final AtomicBoolean stopped = new AtomicBoolean();
        final BiConsumer<JsonNode, String> messageConsumer;
        final ScheduledExecutorService scheduler =
                Executors.newSingleThreadScheduledExecutor(
                        task -> {
                            Thread thread = new Thread(task, "discord-gateway");
                            thread.setDaemon(true);
                            return thread;
                        });
        volatile Connection active;
        volatile Disposable discovery;
        String initialUrl;
        String resumeUrl;
        String sessionId;
        String botId;
        Long sequence;
        long backoffMs = 1000;

        Run(BiConsumer<JsonNode, String> messageConsumer) {
            this.messageConsumer = messageConsumer;
        }

        void execute(Runnable task) {
            if (!stopped.get()) {
                try {
                    scheduler.execute(
                            () -> {
                                if (!stopped.get()) {
                                    task.run();
                                }
                            });
                } catch (RejectedExecutionException ignored) {
                    // Concurrent stop.
                }
            }
        }

        void connect() {
            if (active != null || stopped.get()) {
                return;
            }
            String url = sessionId != null && resumeUrl != null ? resumeUrl : initialUrl;
            if (url == null) {
                discovery =
                        rest.discoverGateway()
                                .subscribe(
                                        value ->
                                                execute(
                                                        () -> {
                                                            initialUrl = value;
                                                            open(value);
                                                        }),
                                        error ->
                                                execute(
                                                        () -> {
                                                            if (error
                                                                                    instanceof
                                                                                    DiscordRestClient
                                                                                                    .RestException
                                                                                            failure
                                                                            && (failure.status()
                                                                                            == 401
                                                                                    || failure
                                                                                                    .status()
                                                                                            == 403)
                                                                    || error
                                                                            instanceof
                                                                            IllegalStateException) {
                                                                log.warn(
                                                                        "Discord gateway discovery"
                                                                            + " failed; stopping");
                                                                stop();
                                                            } else {
                                                                scheduleReconnect(5000);
                                                            }
                                                        }));
                if (stopped.get()) {
                    discovery.dispose();
                }
                return;
            }
            open(url);
        }

        void open(String url) {
            if (stopped.get()) {
                return;
            }
            try {
                URI base = URI.create(url);
                if (!("wss".equals(base.getScheme()) || "ws".equals(base.getScheme()))
                        || base.getHost() == null
                        || base.getFragment() != null) {
                    throw new IllegalArgumentException("Invalid Discord gateway URL");
                }
                URI uri =
                        URI.create(
                                url
                                        + (base.getRawQuery() == null ? "?" : "&")
                                        + "v=10&encoding=json");
                Connection connection = new Connection(this);
                active = connection;
                connection.connecting =
                        rest.httpClient()
                                .newWebSocketBuilder()
                                .connectTimeout(Duration.ofSeconds(30))
                                .buildAsync(uri, connection);
                connection.connecting.whenComplete(
                        (socket, error) -> {
                            if (stopped.get()) {
                                if (socket != null) {
                                    socket.abort();
                                }
                            } else if (error != null) {
                                execute(() -> disconnect(connection, 1006));
                            }
                        });
            } catch (RuntimeException error) {
                log.warn("Discord gateway connection setup failed");
                if (active != null) {
                    disconnect(active, 1006);
                } else {
                    scheduleReconnect(5000);
                }
            }
        }

        void opened(Connection connection, WebSocket socket) {
            if (active != connection || stopped.get()) {
                socket.abort();
                return;
            }
            connection.sendTail = CompletableFuture.completedFuture(socket);
            connection.handshakeTimeout =
                    scheduler.schedule(() -> disconnect(connection, 1006), 30, TimeUnit.SECONDS);
        }

        void frame(Connection connection, String raw) {
            if (active != connection) {
                return;
            }
            JsonNode packet;
            try {
                packet = JSON.readTree(raw);
            } catch (Exception error) {
                log.warn("Ignoring malformed Discord gateway frame");
                return;
            }
            if (packet == null || !packet.path("op").canConvertToInt()) {
                return;
            }
            if (packet.path("s").isIntegralNumber()) {
                sequence = packet.path("s").asLong();
            }
            JsonNode data = packet.path("d");
            switch (packet.path("op").asInt()) {
                case 10 -> hello(connection, data.path("heartbeat_interval").asLong());
                case 11 -> connection.acknowledged = true;
                case 1 -> heartbeat(connection, false);
                case 7 -> disconnect(connection, 1006);
                case 9 -> {
                    if (!data.asBoolean(false)) {
                        clearSession();
                    }
                    disconnect(connection, 1006);
                }
                case 0 -> dispatch(connection, packet.path("t").asText(""), data);
                default -> {
                    /* unrelated gateway event */
                }
            }
        }

        void hello(Connection connection, long interval) {
            if (interval <= 0 || connection.heartbeat != null) {
                disconnect(connection, 1006);
                return;
            }
            connection.acknowledged = true;
            connection.heartbeatIntervalNanos = TimeUnit.MILLISECONDS.toNanos(interval);
            connection.heartbeat =
                    scheduler.scheduleWithFixedDelay(
                            () -> heartbeat(connection, true),
                            ThreadLocalRandom.current().nextLong(interval),
                            interval,
                            TimeUnit.MILLISECONDS);
            ObjectNode packet;
            if (sessionId != null && sequence != null) {
                packet = JSON.createObjectNode().put("op", 6);
                packet.putObject("d")
                        .put("token", token.get())
                        .put("session_id", sessionId)
                        .put("seq", sequence);
            } else {
                packet = JSON.createObjectNode().put("op", 2);
                ObjectNode data = packet.putObject("d");
                data.put("token", token.get()).put("intents", INTENTS);
                data.putObject("properties")
                        .put("os", System.getProperty("os.name", "java"))
                        .put("browser", "agentscope-java")
                        .put("device", "agentscope-java");
            }
            send(connection, packet);
        }

        void heartbeat(Connection connection, boolean periodic) {
            if (active != connection) {
                return;
            }
            if (periodic && !connection.acknowledged) {
                // An explicit heartbeat request can arrive just before the scheduled heartbeat.
                // Give that request a full interval to receive its ACK before reconnecting.
                if (System.nanoTime() - connection.lastHeartbeatNanos
                        >= connection.heartbeatIntervalNanos) {
                    disconnect(connection, 1006);
                }
                return;
            }
            connection.acknowledged = false;
            connection.lastHeartbeatNanos = System.nanoTime();
            ObjectNode packet = JSON.createObjectNode().put("op", 1);
            if (sequence == null) {
                packet.putNull("d");
            } else {
                packet.put("d", sequence);
            }
            send(connection, packet);
        }

        void dispatch(Connection connection, String event, JsonNode data) {
            switch (event) {
                case "READY" -> {
                    botId = data.path("user").path("id").asText(null);
                    sessionId = data.path("session_id").asText(null);
                    resumeUrl = data.path("resume_gateway_url").asText(null);
                    ready(connection);
                }
                case "RESUMED" -> ready(connection);
                case "MESSAGE_CREATE" -> {
                    if (botId != null && !stopped.get()) {
                        try {
                            messageConsumer.accept(data, botId);
                        } catch (RuntimeException e) {
                            log.warn("Discord message handler failed");
                        }
                    }
                }
                default -> {
                    /* unrelated gateway event */
                }
            }
        }

        void ready(Connection connection) {
            if (connection.handshakeTimeout != null) {
                connection.handshakeTimeout.cancel(false);
            }
            backoffMs = 1000;
        }

        void send(Connection connection, JsonNode packet) {
            if (active != connection || connection.socket == null) {
                return;
            }
            // JDK WebSocket permits only one pending sendText. Chain without blocking.
            connection.sendTail =
                    connection.sendTail.thenCompose(
                            socket -> socket.sendText(packet.toString(), true));
            connection.sendTail.whenComplete(
                    (socket, error) -> {
                        if (error != null) {
                            execute(() -> disconnect(connection, 1006));
                        }
                    });
        }

        void disconnect(Connection connection, int closeCode) {
            if (active != connection || stopped.get()) {
                return;
            }
            active = null;
            connection.cancelTimers();
            if (connection.socket != null) {
                connection.socket.abort();
            }
            if (connection.connecting != null && !connection.connecting.isDone()) {
                connection.connecting.cancel(true);
            }
            // Discord documents these codes as non-reconnectable configuration failures.
            if (closeCode == 4004 || (closeCode >= 4010 && closeCode <= 4014)) {
                log.warn("Discord gateway stopped after close code {}", closeCode);
                stop();
                return;
            }
            if (closeCode == 4007 || closeCode == 4009 || closeCode == 1000 || closeCode == 1001) {
                clearSession();
            }
            scheduleReconnect(sessionId != null ? 1000 : 5000);
        }

        void clearSession() {
            sessionId = null;
            resumeUrl = null;
            botId = null;
            sequence = null;
        }

        void scheduleReconnect(long minimumDelay) {
            if (stopped.get()) {
                return;
            }
            long delay = Math.max(minimumDelay, backoffMs);
            backoffMs = Math.min(backoffMs * 2, 30_000);
            try {
                scheduler.schedule(this::connect, delay, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException ignored) {
                // Concurrent stop.
            }
        }

        void stop() {
            if (!stopped.compareAndSet(false, true)) {
                return;
            }
            Disposable pending = discovery;
            if (pending != null) {
                pending.dispose();
            }
            Connection connection = active;
            active = null;
            if (connection != null) {
                connection.cancelTimers();
                if (connection.socket != null) {
                    WebSocket socket = connection.socket;
                    socket.sendClose(WebSocket.NORMAL_CLOSURE, "shutdown")
                            .orTimeout(5, TimeUnit.SECONDS)
                            .whenComplete((closed, error) -> socket.abort());
                } else if (connection.connecting != null) {
                    connection.connecting.cancel(true);
                }
            }
            scheduler.shutdownNow();
        }
    }

    private static final class Connection implements WebSocket.Listener {
        private final Run owner;
        private final StringBuilder partial = new StringBuilder();
        volatile WebSocket socket;
        volatile CompletableFuture<WebSocket> connecting;
        CompletableFuture<WebSocket> sendTail;
        volatile ScheduledFuture<?> heartbeat;
        volatile ScheduledFuture<?> handshakeTimeout;
        boolean acknowledged = true;
        long heartbeatIntervalNanos;
        long lastHeartbeatNanos;

        Connection(Run owner) {
            this.owner = owner;
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            // Publish the transport immediately: stop may race with the queued opened task
            // after the async handshake has already completed.
            socket = webSocket;
            if (owner.stopped.get() || owner.active != this) {
                webSocket.abort();
                return;
            }
            owner.execute(() -> owner.opened(this, webSocket));
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            if (partial.length() + data.length() > MAX_FRAME_CHARS) {
                owner.execute(() -> owner.disconnect(this, 1006));
                return null;
            }
            partial.append(data);
            if (last) {
                String text = partial.toString();
                partial.setLength(0);
                owner.execute(() -> owner.frame(this, text));
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            owner.execute(() -> owner.disconnect(this, statusCode));
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            owner.execute(() -> owner.disconnect(this, 1006));
        }

        void cancelTimers() {
            if (heartbeat != null) {
                heartbeat.cancel(false);
            }
            if (handshakeTimeout != null) {
                handshakeTimeout.cancel(false);
            }
        }
    }
}
