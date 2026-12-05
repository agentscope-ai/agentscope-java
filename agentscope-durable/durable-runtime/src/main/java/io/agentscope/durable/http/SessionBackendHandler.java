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
import io.agentscope.durable.DurableProtocol.Endpoint;
import io.agentscope.durable.DurableTypes.Commit;
import io.agentscope.durable.DurableTypes.ControlCommand;
import io.agentscope.durable.DurableTypes.DelegationTarget;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.Failure;
import io.agentscope.durable.DurableTypes.HarnessSelector;
import io.agentscope.durable.DurableTypes.JobCommand;
import io.agentscope.durable.DurableTypes.Lease;
import io.agentscope.durable.DurableTypes.Restoration;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.SessionSpec;
import io.agentscope.durable.DurableTypes.Signal;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ThreadSpec;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.ExecutionMessages;
import io.agentscope.durable.Executor;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.SessionBackend.ThreadResultDelivery;
import io.agentscope.durable.SessionResources;
import io.agentscope.durable.http.DurableWebFlux.InternalAuthorizer;
import io.agentscope.durable.store.ObjectStore;
import io.agentscope.durable.store.ObjectStore.Reference;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

/** Host wires its authentication/authorization and a blocking-I/O executor explicitly. */
final class SessionBackendHandler {
    private final SessionBackend backend;
    private final InternalAuthorizer authorizer;
    private final DurableWebFlux web;

    SessionBackendHandler(
            SessionBackend backend, InternalAuthorizer authorizer, DurableWebFlux web) {
        this.backend = Objects.requireNonNull(backend);
        this.authorizer = Objects.requireNonNull(authorizer);
        this.web = web;
    }

    private static <T> T get(JsonNode payload, String field, Class<T> type) {
        return DurableJson.convert(payload.get(field), type);
    }

    private static String text(JsonNode payload, String field) {
        var value = payload.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    RouterFunction<ServerResponse> routes(String path) {
        return RouterFunctions.route()
                .POST(
                        path,
                        request ->
                                web.handleJson(
                                        request,
                                        Endpoint.BACKEND,
                                        payload -> invoke(request, payload)))
                .PUT(path, this::upload)
                .GET(path, this::download)
                .build();
    }

    private Object invoke(ServerRequest http, JsonNode request) {
        if ("invokeObject".equals(request.path("operation").asText())) {
            var envelope = request.path("payload");
            var scope = get(envelope, "session", SessionKey.class);
            String operation = envelope.path("operation").asText();
            authorizer.authorize(http, operation, scope);
            byte[] content = backend.readObject(scope, get(envelope, "reference", Reference.class));
            request = DurableJson.parse(new String(content, StandardCharsets.UTF_8));
            DurableProtocol.validateRequest(Endpoint.BACKEND, request);
            if (!operation.equals(request.path("operation").asText())
                    || !scope.equals(DurableHttp.sessionScope(request.path("payload"))))
                throw new DurableException(
                        DurableException.Code.INVALID, "Large request scope or operation differs");
        }
        String op = request.path("operation").asText();
        var p = request.path("payload");
        var lease = p.has("lease") ? get(p, "lease", Lease.class) : null;
        var key = DurableHttp.sessionScope(p);
        var thread =
                p.has("thread")
                        ? get(p, "thread", ThreadKey.class)
                        : lease != null ? lease.thread() : null;
        authorizer.authorize(http, op, key);
        Object result;
        switch (op) {
            case "capabilities" -> result = backend.capabilities();
            case "session" -> result = backend.session(key);
            case "listSessions" ->
                    result =
                            backend.listSessions(
                                    text(p, "namespace"),
                                    text(p, "cursor"),
                                    p.path("limit").asInt());
            case "turns" ->
                    result = backend.turns(thread, text(p, "cursor"), p.path("limit").asInt());
            case "history" ->
                    result = backend.history(thread, text(p, "cursor"), p.path("limit").asInt());
            case "interactions" -> result = backend.interactions(thread, text(p, "turnId"));
            case "control" ->
                    result = backend.control(thread, get(p, "command", ControlCommand.class));
            case "cancelActiveTurns" ->
                    result =
                            backend.cancelActiveTurns(
                                    key, text(p, "requestId"), text(p, "threadId"));
            case "putObject" ->
                    result =
                            backend.putObject(
                                    key, Base64.getDecoder().decode(p.path("data").asText()));
            case "readObject" ->
                    result =
                            Base64.getEncoder()
                                    .encodeToString(
                                            backend.readObject(
                                                    key, get(p, "reference", Reference.class)));
            case "create" -> result = backend.create(get(p, "definition", SessionSpec.class));
            case "createThread" ->
                    result = backend.createThread(get(p, "definition", ThreadSpec.class));
            case "thread" -> result = backend.thread(thread);
            case "threads" ->
                    result = backend.threads(key, text(p, "cursor"), p.path("limit").asInt());
            case "closeSession" -> result = backend.closeSession(key);
            case "closeThread" -> result = backend.closeThread(thread);
            case "admission" ->
                    result = backend.admission(thread, text(p, "requestId")).orElse(null);
            case "submit" -> result = backend.submit(thread, text(p, "requestId"), p.get("input"));
            case "sessions" -> result = backend.sessions(text(p, "after"), p.path("limit").asInt());
            case "ready" -> {
                var harnesses =
                        List.of(DurableJson.convert(p.get("harnesses"), HarnessSelector[].class));
                int limit = p.path("limit").asInt();
                result =
                        key == null
                                ? backend.ready(harnesses, limit)
                                : backend.ready(key, harnesses, limit);
            }
            case "turn" -> result = backend.turn(thread, text(p, "turnId"));
            case "turnProgress" -> result = backend.turnProgress(thread, text(p, "turnId"));
            case "prepareRun" -> result = backend.prepareRun(lease, text(p, "requestId"));
            case "run" -> result = backend.run(thread, text(p, "turnId"), text(p, "runId"));
            case "runs" ->
                    result =
                            backend.runs(
                                    thread,
                                    text(p, "turnId"),
                                    text(p, "cursor"),
                                    p.path("limit").asInt());
            case "step" ->
                    result =
                            backend.step(
                                    thread, text(p, "turnId"), text(p, "runId"), text(p, "stepId"));
            case "steps" ->
                    result =
                            backend.steps(
                                    thread,
                                    text(p, "turnId"),
                                    text(p, "runId"),
                                    text(p, "cursor"),
                                    p.path("limit").asInt());
            case "modelCall" ->
                    result =
                            backend.modelCall(
                                    thread,
                                    text(p, "turnId"),
                                    text(p, "runId"),
                                    text(p, "modelCallId"));
            case "modelCalls" ->
                    result =
                            backend.modelCalls(
                                    thread,
                                    text(p, "turnId"),
                                    text(p, "runId"),
                                    text(p, "stepId"),
                                    text(p, "cursor"),
                                    p.path("limit").asInt());
            case "claim" ->
                    result =
                            backend.claimOutcome(
                                    thread,
                                    text(p, "owner"),
                                    Duration.ofMillis(p.path("duration").asLong()));
            case "leaseControl" -> result = backend.leaseControl(lease);
            case "pendingInputs" -> result = backend.pendingInputs(lease);
            case "renew" ->
                    result =
                            backend.renewControl(
                                    lease, Duration.ofMillis(p.path("duration").asLong()));
            case "release" -> {
                backend.release(lease, Duration.ofMillis(p.path("delay").asLong()));
                result = null;
            }
            case "frame" -> result = backend.frame(lease);
            case "recordFailure" ->
                    result = backend.recordFailure(lease, get(p, "failure", Failure.class));
            case "commit" -> result = backend.commit(lease, get(p, "commit", Commit.class));
            case "journal" ->
                    result =
                            backend.journal(
                                    lease, p.path("after").asLong(), p.path("limit").asInt());
            case "receipt" ->
                    result =
                            backend.receipt(thread, text(p, "turnId"), text(p, "commitId"))
                                    .orElse(null);
            case "execution" -> result = backend.execution(thread, text(p, "executionId"));
            case "delegate", "delegation", "cancelDelegation" -> {
                var parent = get(p, "request", ExecutionRequest.class);
                if (!thread.equals(parent.thread()))
                    throw new DurableException(
                            DurableException.Code.INVALID, "Delegation request scope differs");
                result =
                        switch (op) {
                            case "delegate" ->
                                    backend.delegate(
                                            parent, get(p, "target", DelegationTarget.class));
                            case "delegation" -> backend.delegation(parent).orElse(null);
                            default -> backend.cancelDelegation(parent, text(p, "childTurnId"));
                        };
            }
            case "getToolExecution" ->
                    result =
                            backend.toolExecution(
                                    thread,
                                    text(p, "turnId"),
                                    text(p, "callId"),
                                    text(p, "executionId"));
            case "job" -> result = backend.job(thread, text(p, "jobId"), text(p, "turnId"));
            case "jobs" ->
                    result =
                            backend.jobs(
                                    thread,
                                    p.hasNonNull("status")
                                            ? get(p, "status", TurnStatus.class)
                                            : null,
                                    text(p, "cursor"),
                                    p.path("limit").asInt());
            case "commandJob" ->
                    result = backend.commandJob(thread, get(p, "command", JobCommand.class));
            case "awaitJob" -> {
                var waiter = get(p, "request", ExecutionRequest.class);
                if (!thread.equals(waiter.thread()))
                    throw new DurableException(
                            DurableException.Code.INVALID, "Job wait request scope differs");
                result =
                        backend.awaitJob(
                                waiter, text(p, "jobId"), p.path("timeoutMillis").asLong());
            }
            case "beginDispatch" ->
                    result =
                            backend.beginDispatch(
                                    lease,
                                    text(p, "executionId"),
                                    get(p, "capabilities", Executor.Capabilities.class));
            case "resource" ->
                    result =
                            backend.resource(
                                    lease, get(p, "request", SessionResources.Request.class));
            case "resourceSnapshot" ->
                    result =
                            backend.resourceSnapshot(
                                    lease,
                                    p.path("version").isNull() || p.path("version").isMissingNode()
                                            ? null
                                            : get(p, "version", SessionResources.Version.class));
            case "checkpointResources" ->
                    result = backend.checkpointResources(thread, p.path("position").asLong());
            case "acceptExecutionEvent" -> {
                var event = get(p, "event", ExecutionMessages.Event.class);
                if (!thread.equals(event.request().thread()))
                    throw new DurableException(
                            DurableException.Code.INVALID, "Execution event scope differs");
                backend.acceptExecutionEvent(event);
                result = null;
            }
            case "acceptResult" -> {
                backend.acceptResult(
                        thread, text(p, "executionId"), get(p, "result", ExecutionResult.class));
                result = null;
            }
            case "signal" -> {
                backend.signal(thread, text(p, "turnId"), get(p, "signal", Signal.class));
                result = null;
            }
            case "withdraw" -> {
                backend.withdraw(
                        thread, text(p, "turnId"), text(p, "signalId"), text(p, "requestId"));
                result = null;
            }
            case "rejectNativeToolReconciliation" -> {
                backend.rejectNativeToolReconciliation(lease, text(p, "signalId"));
                result = null;
            }
            case "cancel" -> {
                backend.cancel(thread, text(p, "turnId"), text(p, "requestId"));
                result = null;
            }
            case "snapshot" ->
                    result = thread == null ? backend.snapshot(key) : backend.snapshot(thread);
            case "events" ->
                    result =
                            thread == null
                                    ? backend.events(
                                            key, text(p, "cursor"), p.path("limit").asInt())
                                    : backend.events(
                                            thread, text(p, "cursor"), p.path("limit").asInt());
            case "eventsBefore" ->
                    result =
                            thread == null
                                    ? backend.eventsBefore(
                                            key, text(p, "cursor"), p.path("limit").asInt())
                                    : backend.eventsBefore(
                                            thread, text(p, "cursor"), p.path("limit").asInt());
            case "pendingThreadResults" ->
                    result = backend.pendingThreadResults(p.path("limit").asInt());
            case "deliverThreadResult" -> {
                var delivery = get(p, "delivery", ThreadResultDelivery.class);
                if (!thread.equals(delivery.target()) || !key.equals(delivery.source().session()))
                    throw new DurableException(
                            DurableException.Code.INVALID, "Child result scope differs");
                result = backend.deliverThreadResult(delivery);
            }
            case "checkpoints" ->
                    result =
                            backend.checkpoints(
                                    thread, p.path("after").asLong(), p.path("limit").asInt());
            case "checkpoint" -> result = backend.checkpoint(thread, p.path("position").asLong());
            case "checkpointJournal" ->
                    result =
                            backend.checkpointJournal(
                                    thread,
                                    p.path("position").asLong(),
                                    p.path("after").asLong(),
                                    p.path("limit").asInt());
            case "restore" -> {
                var restoration = get(p, "restoration", Restoration.class);
                if (!thread.equals(restoration.target().key()))
                    throw new DurableException(
                            DurableException.Code.INVALID, "Restoration scope differs");
                result = backend.restore(restoration);
            }
            case "pruneEvents" -> {
                if (thread == null) backend.pruneEvents(key, text(p, "throughCursor"));
                else backend.pruneEvents(thread, text(p, "throughCursor"));
                result = null;
            }
            default ->
                    throw new DurableException(DurableException.Code.INVALID, "Unknown operation");
        }
        return result;
    }

    private Mono<ServerResponse> upload(ServerRequest request) {
        return web.io(() -> objectMetadata(request, "putObject"))
                .flatMap(
                        metadata ->
                                web.readBody(
                                                request,
                                                ObjectStore.MAX_BYTES,
                                                "Object exceeds size limit")
                                        .flatMap(
                                                bytes ->
                                                        DurableWebFlux.result(
                                                                backend.putObject(
                                                                        get(
                                                                                metadata,
                                                                                "session",
                                                                                SessionKey.class),
                                                                        bytes))))
                .onErrorResume(DurableWebFlux::error);
    }

    private Mono<ServerResponse> download(ServerRequest request) {
        return web.io(
                        () -> {
                            var metadata = objectMetadata(request, "readObject");
                            return backend.readObject(
                                    get(metadata, "session", SessionKey.class),
                                    get(metadata, "reference", Reference.class));
                        })
                .flatMap(
                        bytes ->
                                ServerResponse.ok()
                                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                                        .cacheControl(CacheControl.noStore())
                                        .bodyValue(bytes))
                .onErrorResume(DurableWebFlux::error);
    }

    private JsonNode objectMetadata(ServerRequest request, String operation) {
        if (!DurableProtocol.VERSION.equals(request.headers().firstHeader("X-Durable-Version")))
            throw new DurableException(DurableException.Code.INVALID, "Invalid object request");
        String header = request.headers().firstHeader("X-Durable-Object");
        if (header == null || header.length() > 4096)
            throw new DurableException(DurableException.Code.INVALID, "Invalid object metadata");
        var metadata =
                DurableJson.parse(
                        new String(Base64.getUrlDecoder().decode(header), StandardCharsets.UTF_8));
        DurableProtocol.validate("objectRequest", metadata);
        authorizer.authorize(request, operation, get(metadata, "session", SessionKey.class));
        return metadata;
    }
}
