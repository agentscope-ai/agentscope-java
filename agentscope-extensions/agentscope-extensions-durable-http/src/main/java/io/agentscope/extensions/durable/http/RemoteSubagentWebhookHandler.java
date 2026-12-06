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
package io.agentscope.extensions.durable.http;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.WaitCondition;
import io.agentscope.durable.store.RecordStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.crypto.spec.SecretKeySpec;

/** Receives signed reconciliation hints for one configured remote deployment. */
public final class RemoteSubagentWebhookHandler implements HttpHandler {
    private static final int MAX_BODY = 16 * 1024;
    private static final long TIMESTAMP_WINDOW = Duration.ofMinutes(5).toSeconds();
    private static final Set<String> RECONCILE_EVENTS =
            Set.of(
                    "turn.succeeded",
                    "turn.failed",
                    "turn.cancelled",
                    "turn.converted",
                    "interaction.requested",
                    "interaction.resolved");

    private final DurableRuntime parent;
    private final String endpointId;
    private final SecretKeySpec secret;
    private final RecordStore routes;
    private final Clock clock;

    public RemoteSubagentWebhookHandler(
            DurableRuntime parent, String endpointId, byte[] secret, RecordStore routes) {
        this(parent, endpointId, secret, routes, Clock.systemUTC());
    }

    RemoteSubagentWebhookHandler(
            DurableRuntime parent,
            String endpointId,
            byte[] secret,
            RecordStore routes,
            Clock clock) {
        this.parent = Objects.requireNonNull(parent);
        this.endpointId = DurableJson.text(endpointId, "endpointId");
        if (secret.length < 24) throw new IllegalArgumentException("Webhook secret is too short");
        this.secret = new SecretKeySpec(secret, "HmacSHA256");
        this.routes = Objects.requireNonNull(routes);
        this.clock = Objects.requireNonNull(clock);
    }

    private record Route(ThreadKey local, String turnId) {}

    static void register(
            RecordStore routes,
            String endpointId,
            ThreadKey remote,
            String remoteTurn,
            ThreadKey local,
            String localTurn) {
        var route = DurableJson.value(new Route(local, localTurn));
        routes.transaction(
                routeKey(endpointId, remote, remoteTurn),
                tx -> {
                    var previous = tx.get("");
                    if (previous != null && !previous.isNull() && !previous.equals(route))
                        throw new DurableException(
                                DurableException.Code.CONFLICT, "Remote Turn already routed");
                    if (previous == null || previous.isNull()) tx.put("", route);
                    return null;
                });
    }

    private static String routeKey(String endpointId, ThreadKey remote, String turnId) {
        return "remote-job-webhook:" + DurableJson.hash(List.of(endpointId, remote, turnId));
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            try {
                handleNotification(exchange);
                exchange.sendResponseHeaders(204, -1);
            } catch (RuntimeException error) {
                DurableHttp.error(exchange, error);
            }
        }
    }

    private void handleNotification(HttpExchange exchange) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod()))
            throw new IllegalArgumentException("POST required");
        var bytes = exchange.getRequestBody().readNBytes(MAX_BODY + 1);
        if (bytes.length > MAX_BODY) throw new IllegalArgumentException("Webhook body too large");
        var body = new String(bytes, StandardCharsets.UTF_8);
        var headers = exchange.getRequestHeaders();
        String id = headers.getFirst("webhook-id");
        String time = headers.getFirst("webhook-timestamp");
        String signatures = headers.getFirst("webhook-signature");
        if (id == null || time == null || signatures == null || !valid(id, time, body, signatures))
            throw new SecurityException("Invalid webhook signature or timestamp");
        var event = DurableJson.parse(body);
        if (!"1".equals(event.path("schemaVersion").asText())
                || !RECONCILE_EVENTS.contains(event.path("type").asText())) return;
        var session = DurableJson.convert(event.required("session"), SessionKey.class);
        String remoteEvent = DurableJson.text(event.path("eventId").textValue(), "eventId");
        if (!id.equals("evt_" + DurableJson.hash(List.of(session, remoteEvent))))
            throw new SecurityException("Webhook ID changed");
        var remote = new ThreadKey(session, event.path("threadId").textValue());
        String remoteTurn = DurableJson.text(event.path("turnId").textValue(), "turnId");
        var data = routes.snapshot(routeKey(endpointId, remote, remoteTurn), tx -> tx.get(""));
        if (data == null || data.isNull()) return;
        var route = DurableJson.convert(data, Route.class);
        try {
            parent.getSession(route.local().session())
                    .getThread(route.local().threadId())
                    .getTurn(route.turnId())
                    .signal(
                            "webhook:" + id,
                            WaitCondition.REMOTE_SUBAGENT_EVENT,
                            DurableJson.value(remoteEvent));
        } catch (DurableException error) {
            // A result that already settled locally needs no additional reconciliation.
            if (error.code() != DurableException.Code.CONFLICT
                    && error.code() != DurableException.Code.NOT_FOUND) throw error;
        }
    }

    private boolean valid(String id, String time, String body, String signatures) {
        try {
            long timestamp = Long.parseLong(time);
            long now = clock.instant().getEpochSecond();
            if (timestamp < now - TIMESTAMP_WINDOW || timestamp > now + TIMESTAMP_WINDOW)
                return false;
            byte[] expected = DurableWebhookPublisher.sign(secret, id + "." + time + "." + body);
            for (String signature : signatures.split(" ")) {
                if (signature.startsWith("v1,")
                        && MessageDigest.isEqual(
                                expected, Base64.getDecoder().decode(signature.substring(3))))
                    return true;
            }
            return false;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }
}
