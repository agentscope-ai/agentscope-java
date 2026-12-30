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
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableProtocol;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.ControlKind;
import io.agentscope.durable.DurableTypes.EventFilter;
import io.agentscope.durable.DurableTypes.JobAction;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.EventStreamOptions;
import io.agentscope.durable.EventStreamOptions.EventDeltaType;
import io.agentscope.durable.SessionEventStream;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;

/** Public Agent API operations and authorization scopes shared by HTTP hosts. */
public final class DurableHttpApi {
    private static final Set<String> EVENT_QUERY =
            Set.of("namespace", "sessionId", "cursor", "threadId", "turnId", "runId", "deltas");

    /**
     * Validated public request scope. Null fields denote absent selectors. For RESPOND the
     * target is the interaction ID, for STEER_QUEUED it is the source Turn, and for a job
     * command it is the job ID. A session-wide operation has no Thread selector.
     * The optional userId on createSession and listSessions is a client-supplied selector.
     * Policies enforcing user isolation must check it against the authenticated caller.
     */
    public record Scope(
            String operation,
            String namespace,
            SessionKey session,
            String threadId,
            String turnId,
            String runId,
            ControlKind controlKind,
            String target,
            JobAction jobAction,
            String userId) {
        public Scope(
                String operation,
                String namespace,
                SessionKey session,
                String threadId,
                String turnId,
                String runId,
                ControlKind controlKind,
                String target,
                JobAction jobAction) {
            this(
                    operation,
                    namespace,
                    session,
                    threadId,
                    turnId,
                    runId,
                    controlKind,
                    target,
                    jobAction,
                    null);
        }
    }

    @FunctionalInterface
    public interface Authorizer<R> {
        void authorize(R request, String operation, String namespace, SessionKey session);

        default void authorizeScope(R request, Scope scope) {
            authorize(request, scope.operation(), scope.namespace(), scope.session());
        }

        /** Apply one policy to the public operation endpoint and SSE, including reconnects. */
        static <R> Authorizer<R> scoped(BiConsumer<R, Scope> policy) {
            Objects.requireNonNull(policy);
            return new Authorizer<>() {
                public void authorize(
                        R request, String operation, String namespace, SessionKey session) {
                    policy.accept(
                            request,
                            new Scope(
                                    operation, namespace, session, null, null, null, null, null,
                                    null));
                }

                @Override
                public void authorizeScope(R request, Scope scope) {
                    policy.accept(request, scope);
                }
            };
        }
    }

    @FunctionalInterface
    public interface InternalAuthorizer<R> {
        /** A null Session identifies a host-level operation such as an initial Hands connection. */
        void authorize(R request, String operation, SessionKey session);
    }

    public static <R> Object invoke(
            DurableRuntime runtime, R request, Authorizer<R> authorizer, JsonNode envelope) {
        DurableProtocol.validateRequest(DurableProtocol.Endpoint.USER, envelope);
        var operation = DurableJson.convert(envelope, DurableProtocol.Request.class);
        authorize(request, operation, authorizer);
        return runtime.invoke(operation);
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
        String operation = request.operation();
        var selector = payload.has("filter") ? payload.path("filter") : payload;
        var command = payload.path("command");
        String turn = selector.path("turnId").asText(null);
        ControlKind kind = null;
        String target = null;
        JobAction action = null;
        switch (operation) {
            case "control" -> {
                kind = ControlKind.valueOf(command.required("kind").asText());
                turn = command.required("turnId").asText();
                target = command.path("target").asText(null);
            }
            case "editQueuedInput" -> kind = ControlKind.EDIT_QUEUED;
            case "convertQueuedToSteer" -> {
                kind = ControlKind.STEER_QUEUED;
                turn = payload.required("targetTurnId").asText();
                target = payload.required("sourceTurnId").asText();
            }
            case "commandJob" -> {
                action = JobAction.valueOf(command.required("action").asText());
                turn = command.path("turnId").asText(null);
                target = command.required("jobId").asText();
            }
        }
        authorizer.authorizeScope(
                http,
                new Scope(
                        operation,
                        namespace,
                        session,
                        selector.path("threadId").asText(null),
                        turn,
                        selector.path("runId").asText(null),
                        kind,
                        target,
                        action,
                        payload.path("userId").asText(null)));
        if ("fork".equals(request.operation()) || "forkSession".equals(request.operation())) {
            boolean createSession = "forkSession".equals(request.operation());
            var destinationKey =
                    createSession ? payload.path("target") : payload.path("target").path("session");
            var destination = DurableJson.convert(destinationKey, SessionKey.class);
            authorizer.authorizeScope(
                    http,
                    new Scope(
                            createSession ? "createSession" : "forkTarget",
                            destination.namespace(),
                            destination,
                            createSession
                                    ? "main"
                                    : payload.required("target").required("threadId").asText(),
                            null,
                            null,
                            null,
                            null,
                            null));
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
        var filter =
                new EventFilter(
                        first(query, "threadId"), first(query, "turnId"), first(query, "runId"));
        authorizer.authorizeScope(
                request,
                new Scope(
                        "events",
                        session.namespace(),
                        session,
                        filter.threadId(),
                        filter.turnId(),
                        filter.runId(),
                        null,
                        null,
                        null));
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
