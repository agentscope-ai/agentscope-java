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
package io.agentscope.durable;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableTypes.CheckpointRestore;
import io.agentscope.durable.DurableTypes.ControlCommand;
import io.agentscope.durable.DurableTypes.ControlKind;
import io.agentscope.durable.DurableTypes.EventFilter;
import io.agentscope.durable.DurableTypes.JobCommand;
import io.agentscope.durable.DurableTypes.PreviewIdentity;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.SessionSpec;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ThreadSpec;
import io.agentscope.durable.DurableTypes.TurnStatus;
import java.util.List;

/** One local implementation of the public operation contract, also used by HTTP handlers. */
final class DurableOperations {
    static final List<String> OPERATIONS =
            List.of(
                    "capabilities",
                    "createSession",
                    "getSession",
                    "listSessions",
                    "closeSession",
                    "createThread",
                    "getUsage",
                    "getTaskGraph",
                    "getThreadState",
                    "getThread",
                    "listThreads",
                    "closeThread",
                    "listTurns",
                    "history",
                    "submit",
                    "getToolExecution",
                    "editQueuedInput",
                    "convertQueuedToSteer",
                    "getTurn",
                    "getTurnProgress",
                    "getJob",
                    "listJobs",
                    "commandJob",
                    "getRun",
                    "listRuns",
                    "getStep",
                    "listSteps",
                    "getModelCall",
                    "listModelCalls",
                    "control",
                    "cancelActiveTurns",
                    "interactions",
                    "previewEligibility",
                    "snapshot",
                    "events",
                    "eventsBefore",
                    "checkpoints",
                    "checkpointHistory",
                    "restore",
                    "fork",
                    "forkSession");
    private final DurableRuntime runtime;
    private final SessionBackend backend;

    DurableOperations(DurableRuntime runtime, SessionBackend backend) {
        this.runtime = runtime;
        this.backend = backend;
    }

    JsonNode invoke(DurableProtocol.Request request) {
        var p = request.payload();
        SessionKey key =
                p.has("session") ? DurableJson.convert(p.get("session"), SessionKey.class) : null;
        ThreadKey thread =
                p.hasNonNull("threadId") ? new ThreadKey(key, p.path("threadId").asText()) : null;
        Object result =
                switch (request.operation()) {
                    case "capabilities" -> runtime.localUserCapabilities();
                    case "createSession" ->
                            backend.create(
                                    new SessionSpec(
                                            key,
                                            runtime.binding(key, p.path("definition").asText()),
                                            p.get("metadata")));
                    case "getSession" -> backend.session(key);
                    case "closeSession" -> backend.closeSession(key);
                    case "createThread" ->
                            backend.createThread(
                                    new ThreadSpec(
                                            thread,
                                            runtime.binding(key, p.path("definition").asText())));
                    case "getUsage" ->
                            backend.usage(
                                    key,
                                    text(p, "threadId"),
                                    text(p, "turnId"),
                                    text(p, "runId"),
                                    true);
                    case "getTaskGraph" -> backend.taskGraph(thread, text(p, "turnId"));
                    case "getThreadState" -> backend.threadState(thread, text(p, "name"));
                    case "getThread" -> backend.thread(thread);
                    case "listThreads" ->
                            backend.threads(key, text(p, "cursor"), p.path("limit").asInt());
                    case "closeThread" -> backend.closeThread(thread);
                    case "listSessions" ->
                            backend.listSessions(
                                    p.path("namespace").asText(),
                                    text(p, "cursor"),
                                    p.path("limit").asInt());
                    case "listTurns" ->
                            backend.turns(thread, text(p, "cursor"), p.path("limit").asInt());
                    case "history" ->
                            backend.history(thread, text(p, "cursor"), p.path("limit").asInt());
                    case "getToolExecution" ->
                            backend.toolExecution(
                                    thread,
                                    text(p, "turnId"),
                                    text(p, "callId"),
                                    text(p, "executionId"));
                    case "submit" ->
                            backend.submit(thread, p.path("requestId").asText(), p.get("input"));
                    case "editQueuedInput" ->
                            backend.control(
                                    thread,
                                    new ControlCommand(
                                            text(p, "turnId"),
                                            text(p, "requestId"),
                                            ControlKind.EDIT_QUEUED,
                                            null,
                                            p.get("input"),
                                            p.path("expectedInputRevision").asLong()));
                    case "convertQueuedToSteer" ->
                            backend.control(
                                    thread,
                                    new ControlCommand(
                                            text(p, "targetTurnId"),
                                            text(p, "requestId"),
                                            ControlKind.STEER_QUEUED,
                                            text(p, "sourceTurnId"),
                                            null,
                                            p.path("expectedInputRevision").asLong()));
                    case "getTurn" -> backend.turn(thread, p.path("turnId").asText());
                    case "getTurnProgress" -> backend.turnProgress(thread, text(p, "turnId"));
                    case "getJob" -> backend.job(thread, text(p, "jobId"), text(p, "turnId"));
                    case "listJobs" ->
                            backend.jobs(
                                    thread,
                                    p.hasNonNull("status")
                                            ? TurnStatus.valueOf(text(p, "status"))
                                            : null,
                                    text(p, "cursor"),
                                    p.path("limit").asInt());
                    case "commandJob" ->
                            backend.commandJob(
                                    thread,
                                    DurableJson.convert(p.get("command"), JobCommand.class));
                    case "getRun" -> backend.run(thread, text(p, "turnId"), text(p, "runId"));
                    case "listRuns" ->
                            backend.runs(
                                    thread,
                                    text(p, "turnId"),
                                    text(p, "cursor"),
                                    p.path("limit").asInt());
                    case "getStep" ->
                            backend.step(
                                    thread, text(p, "turnId"), text(p, "runId"), text(p, "stepId"));
                    case "listSteps" ->
                            backend.steps(
                                    thread,
                                    text(p, "turnId"),
                                    text(p, "runId"),
                                    text(p, "cursor"),
                                    p.path("limit").asInt());
                    case "getModelCall" ->
                            backend.modelCall(
                                    thread,
                                    text(p, "turnId"),
                                    text(p, "runId"),
                                    text(p, "modelCallId"));
                    case "listModelCalls" ->
                            backend.modelCalls(
                                    thread,
                                    text(p, "turnId"),
                                    text(p, "runId"),
                                    text(p, "stepId"),
                                    text(p, "cursor"),
                                    p.path("limit").asInt());
                    case "control" ->
                            backend.control(
                                    thread,
                                    DurableJson.convert(p.get("command"), ControlCommand.class));
                    case "cancelActiveTurns" ->
                            backend.cancelActiveTurns(
                                    key, text(p, "requestId"), text(p, "threadId"));
                    case "previewEligibility" ->
                            backend.previewEligibility(
                                    key,
                                    List.of(
                                            DurableJson.convert(
                                                    p.required("identities"),
                                                    PreviewIdentity[].class)));
                    case "interactions" ->
                            p.path("answerableOnly").asBoolean()
                                    ? backend.answerableInteractions(
                                            thread, p.path("turnId").asText())
                                    : backend.interactions(thread, p.path("turnId").asText());
                    case "snapshot" -> {
                        var selector = filter(key, p);
                        var scope = selector.threadId();
                        yield selector.select(
                                scope == null
                                        ? backend.snapshot(key)
                                        : backend.snapshot(new ThreadKey(key, scope)));
                    }
                    case "events" -> {
                        var selector = filter(key, p);
                        var cursor = text(p, "cursor");
                        int limit = p.path("limit").asInt();
                        var scope = selector.threadId();
                        yield selector.select(
                                scope == null
                                        ? backend.events(key, cursor, limit)
                                        : backend.events(new ThreadKey(key, scope), cursor, limit));
                    }
                    case "eventsBefore" -> {
                        var selector = filter(key, p);
                        var cursor = text(p, "cursor");
                        int limit = p.path("limit").asInt();
                        var scope = selector.threadId();
                        yield selector.select(
                                scope == null
                                        ? backend.eventsBefore(key, cursor, limit)
                                        : backend.eventsBefore(
                                                new ThreadKey(key, scope), cursor, limit));
                    }
                    case "checkpointHistory" ->
                            runtime.checkpointHistory(
                                    thread, p.path("after").asLong(), p.path("limit").asInt());
                    case "checkpoints" ->
                            backend.checkpoints(
                                    thread, p.path("after").asLong(), p.path("limit").asInt());
                    case "restore" ->
                            runtime.restore(
                                    new CheckpointRestore(
                                            thread,
                                            p.path("position").asLong(),
                                            backend.thread(thread).definition(),
                                            p.path("expectedPosition").asLong(),
                                            p.path("requestId").asText()));
                    case "fork", "forkSession" -> {
                        var source = backend.thread(thread).definition();
                        boolean createSession = "forkSession".equals(request.operation());
                        var targetKey =
                                createSession
                                        ? new ThreadKey(
                                                DurableJson.convert(
                                                        p.get("target"), SessionKey.class),
                                                "main")
                                        : DurableJson.convert(p.get("target"), ThreadKey.class);
                        if (!key.namespace().equals(targetKey.session().namespace())
                                || thread.equals(targetKey)
                                || (createSession && key.equals(targetKey.session())))
                            throw new DurableException(
                                    DurableException.Code.INVALID,
                                    "Fork requires a distinct destination in the same namespace");
                        var target = new ThreadSpec(targetKey, source.binding());
                        runtime.restore(
                                new CheckpointRestore(
                                        thread,
                                        p.path("position").asLong(),
                                        target,
                                        0,
                                        p.path("requestId").asText(),
                                        createSession));
                        yield createSession
                                ? backend.session(targetKey.session())
                                : backend.thread(targetKey);
                    }
                    default ->
                            throw new DurableException(
                                    DurableException.Code.INVALID, "Unknown public operation");
                };
        return DurableJson.value(result);
    }

    private static String text(JsonNode p, String field) {
        return p.hasNonNull(field) ? p.get(field).asText() : null;
    }

    private EventFilter filter(SessionKey session, JsonNode payload) {
        var filter =
                payload.has("filter")
                        ? DurableJson.convert(payload.get("filter"), EventFilter.class)
                        : EventFilter.all();
        if (filter.threadId() != null) {
            var thread = new ThreadKey(session, filter.threadId());
            if (filter.runId() != null) backend.run(thread, filter.turnId(), filter.runId());
            else if (filter.turnId() != null) backend.turn(thread, filter.turnId());
            else backend.thread(thread);
        }
        return filter;
    }
}
