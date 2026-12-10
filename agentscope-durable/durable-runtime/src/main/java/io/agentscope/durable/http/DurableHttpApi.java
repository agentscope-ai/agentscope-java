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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableProtocol;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.EventFilter;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.EventStreamOptions;
import io.agentscope.durable.EventStreamOptions.EventDeltaType;
import io.agentscope.durable.SessionEventStream;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Public Agent API operations and authorization scopes shared by HTTP hosts. */
public final class DurableHttpApi {
    private static final Set<String> EVENT_QUERY =
            Set.of("namespace", "sessionId", "cursor", "threadId", "turnId", "runId", "deltas");

    @FunctionalInterface
    public interface Authorizer<R> {
        void authorize(R request, String operation, String namespace, SessionKey session);
    }

    @FunctionalInterface
    public interface InternalAuthorizer<R> {
        /** A null Session identifies a host-level operation such as an initial Hands connection. */
        void authorize(R request, String operation, SessionKey session);
    }

    public static <R> Object invoke(
            DurableRuntime runtime, R request, Authorizer<R> authorizer, JsonNode envelope) {
        return invoke(runtime, request, authorizer, envelope, null);
    }

    /**
     * Invokes a public Agent API operation, mapping an optional {@code Idempotency-Key} header onto
     * the {@code submit} {@code requestId}.
     */
    public static <R> Object invoke(
            DurableRuntime runtime,
            R request,
            Authorizer<R> authorizer,
            JsonNode envelope,
            List<String> idempotencyKeys) {
        var normalized = applyIdempotencyKey(envelope, idempotencyKeys);
        DurableProtocol.validateRequest(DurableProtocol.Endpoint.USER, normalized);
        var operation = DurableJson.convert(normalized, DurableProtocol.Request.class);
        authorize(request, operation, authorizer);
        return runtime.invoke(operation);
    }

    static JsonNode applyIdempotencyKey(JsonNode envelope, List<String> idempotencyKeys) {
        if (envelope == null
                || idempotencyKeys == null
                || idempotencyKeys.isEmpty()
                || !"submit".equals(envelope.path("operation").asText())
                || !(envelope.get("payload") instanceof ObjectNode payload)) {
            return envelope;
        }
        String key = idempotencyKeys.get(0);
        if (idempotencyKeys.size() != 1 || key == null || key.isBlank() || key.indexOf(',') >= 0) {
            throw new DurableException(
                    DurableException.Code.INVALID,
                    "Expected one non-blank Idempotency-Key without commas");
        }
        var requestId = payload.get("requestId");
        if (requestId == null) {
            var copy = envelope.deepCopy();
            ((ObjectNode) copy.get("payload")).put("requestId", key);
            return copy;
        }
        if (!key.equals(requestId.textValue())) {
            throw new DurableException(
                    DurableException.Code.INVALID, "Idempotency-Key must match requestId");
        }
        return envelope;
    }

    private static <R> void authorize(
            R http, DurableProtocol.Request request, Authorizer<R> authorizer) {
        var payload = request.payload();
        SessionKey session =
                payload.has("session")
                        ? DurableJson.convert(payload.get("session"), SessionKey.class)
                        : null;
        String namespace =
                session == null ? payload.path("namespace").asText(null) : session.namespace();
        authorizer.authorize(http, request.operation(), namespace, session);
        if ("fork".equals(request.operation()) || "forkSession".equals(request.operation())) {
            boolean createSession = "forkSession".equals(request.operation());
            var target =
                    createSession ? payload.path("target") : payload.path("target").path("session");
            var destination = DurableJson.convert(target, SessionKey.class);
            authorizer.authorize(
                    http,
                    createSession ? "createSession" : "forkTarget",
                    destination.namespace(),
                    destination);
        }
    }

    public static <R> SessionEventStream events(
            DurableRuntime runtime,
            R request,
            Authorizer<R> authorizer,
            Map<String, List<String>> query,
            String lastEventId,
            EventDeltaType... defaults) {
        for (var entry : query.entrySet()) {
            if (!EVENT_QUERY.contains(entry.getKey()) || entry.getValue().size() != 1)
                throw new DurableException(DurableException.Code.INVALID, "Invalid SSE query");
        }
        var session = new SessionKey(first(query, "namespace"), first(query, "sessionId"));
        authorizer.authorize(request, "events", session.namespace(), session);
        var filter =
                new EventFilter(
                        first(query, "threadId"), first(query, "turnId"), first(query, "runId"));
        String cursor = lastEventId;
        if (cursor == null || cursor.isBlank()) cursor = first(query, "cursor");
        var options = EventStreamOptions.builder().after(cursor);
        var requestedDeltas = first(query, "deltas");
        if (requestedDeltas == null) options.deltas(defaults);
        else
            for (var delta : requestedDeltas.split(",", -1))
                options.deltas(EventDeltaType.valueOf(delta));
        return runtime.getSession(session).streamEvents(filter, options.build());
    }

    private static String first(Map<String, List<String>> query, String key) {
        var values = query.get(key);
        return values == null || values.isEmpty() ? null : values.get(0);
    }

    private DurableHttpApi() {}
}
