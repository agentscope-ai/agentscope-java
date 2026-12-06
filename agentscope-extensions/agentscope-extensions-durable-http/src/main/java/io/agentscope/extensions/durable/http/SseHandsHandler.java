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

package io.agentscope.extensions.durable.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableProtocol;
import io.agentscope.durable.ExecutionMessages.Event;
import io.agentscope.durable.worker.QueuedExecutor;
import io.agentscope.extensions.durable.http.HandsMailbox.Delivery;
import io.agentscope.extensions.durable.http.HandsMailbox.Receipt;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.function.BooleanSupplier;

final class SseHandsHandler implements HttpHandler {
    private static final Duration HEARTBEAT = Duration.ofSeconds(5);
    private static final Duration CONNECTION_AGE = Duration.ofMinutes(2);
    private final HandsMailbox mailbox;
    private final QueuedExecutor executor;
    private final SessionBackendHandler.Authorizer authorizer;
    private final Duration pollInterval;
    private final BooleanSupplier closed;
    private final Semaphore streams = new Semaphore(64);

    SseHandsHandler(
            HandsMailbox mailbox,
            QueuedExecutor executor,
            SessionBackendHandler.Authorizer authorizer,
            Duration pollInterval,
            BooleanSupplier closed) {
        this.mailbox = mailbox;
        this.executor = executor;
        this.authorizer = Objects.requireNonNull(authorizer);
        this.pollInterval = pollInterval;
        this.closed = closed;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            try {
                String path = exchange.getRequestURI().getRawPath();
                String base = exchange.getHttpContext().getPath();
                if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
                switch (path.substring(base.length())) {
                    case "/commands/stream" -> stream(exchange);
                    case "/receipts" -> receipt(exchange);
                    case "/events" -> event(exchange);
                    default ->
                            throw new DurableException(
                                    DurableException.Code.NOT_FOUND, "Unknown Hands endpoint");
                }
            } catch (RuntimeException failure) {
                DurableHttp.error(exchange, failure);
            }
        }
    }

    private void receipt(HttpExchange exchange) throws IOException {
        // Authorize the mounted route before reading an untrusted request body.
        authorizer.authorize(exchange, "receipt", null);
        var receipt = DurableJson.convert(readPost(exchange), Receipt.class);
        authorizer.authorize(exchange, "receipt", receipt.session());
        DurableHttp.result(exchange, mailbox.acknowledge(receipt));
    }

    private void event(HttpExchange exchange) throws IOException {
        authorizer.authorize(exchange, "event", null);
        var payload = readPost(exchange);
        DurableProtocol.validate("executionEvent", payload);
        var event = DurableJson.convert(payload, Event.class);
        authorizer.authorize(exchange, "event", event.request().session());
        executor.receive(event);
        DurableHttp.result(exchange, true);
    }

    private static JsonNode readPost(HttpExchange exchange) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod()))
            throw new IllegalArgumentException("POST required");
        byte[] payload = exchange.getRequestBody().readNBytes(DurableHttp.MAX_REQUEST_BYTES + 1);
        if (payload.length > DurableHttp.MAX_REQUEST_BYTES)
            throw new IllegalArgumentException("Hands request is too large");
        return DurableJson.parse(new String(payload, StandardCharsets.UTF_8));
    }

    private void stream(HttpExchange exchange) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod()))
            throw new IllegalArgumentException("GET required");
        authorizer.authorize(exchange, "stream", null);
        if (closed.getAsBoolean() || !streams.tryAcquire())
            throw new DurableException(
                    DurableException.Code.UNAVAILABLE, "Hands stream capacity unavailable");
        try {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("X-Accel-Buffering", "no");
            exchange.sendResponseHeaders(200, 0);
            var output = exchange.getResponseBody();
            var writer = new SseEventWriter(output);
            writer.heartbeat();
            long deadline = System.nanoTime() + CONNECTION_AGE.toNanos();
            long heartbeat = System.nanoTime() + HEARTBEAT.toNanos();
            Delivery pending = null;
            while (!closed.getAsBoolean() && System.nanoTime() < deadline) {
                long generation = mailbox.generation();
                if (pending != null && !mailbox.pending(pending)) pending = null;
                if (pending == null) {
                    pending = mailbox.claim();
                    if (pending != null) {
                        output.write(
                                ("data: " + DurableJson.value(pending) + "\n\n")
                                        .getBytes(StandardCharsets.UTF_8));
                        output.flush();
                    }
                }
                if (System.nanoTime() >= heartbeat) {
                    writer.heartbeat();
                    heartbeat = System.nanoTime() + HEARTBEAT.toNanos();
                }
                mailbox.awaitChange(generation, pollInterval);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException | UncheckedIOException disconnected) {
            // No receipt was inferred from the connection. The mailbox lease expires naturally.
        } catch (RuntimeException failure) {
            SseHandsExecutor.report(failure);
        } finally {
            streams.release();
        }
    }
}
