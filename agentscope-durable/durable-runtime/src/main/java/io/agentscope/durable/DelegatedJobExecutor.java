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
import io.agentscope.durable.DurableMessages.Input;
import io.agentscope.durable.DurableTypes.DelegationTarget;
import io.agentscope.durable.DurableTypes.DelegationView;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.JobAction;
import io.agentscope.durable.DurableTypes.JobCommand;
import io.agentscope.durable.DurableTypes.TurnStatus;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/** Runs Job tools against child Turns in the same Session backend. */
public final class DelegatedJobExecutor implements Executor {
    public static final String START = "start_job";
    public static final String GET = "get_job";
    public static final String AWAIT = "await_job";
    public static final String LIST = "list_jobs";
    public static final String CANCEL = "cancel_job";
    public static final String UPDATE = "update_job";

    private final SessionBackend backend;
    private final Function<ExecutionRequest, DelegationTarget> targets;
    private final boolean allowCompletionWakeups;

    /** Uses the same completion policy with automatic parent Turns disabled by the host. */
    public DelegatedJobExecutor(
            SessionBackend backend, Function<ExecutionRequest, DelegationTarget> targets) {
        this(backend, targets, false);
    }

    /** The start target must use DelegationExecutor.childThread(request). */
    public DelegatedJobExecutor(
            SessionBackend backend,
            Function<ExecutionRequest, DelegationTarget> targets,
            boolean allowCompletionWakeups) {
        this.backend = Objects.requireNonNull(backend);
        this.targets = Objects.requireNonNull(targets);
        this.allowCompletionWakeups = allowCompletionWakeups;
    }

    @Override
    public Capabilities capabilities() {
        return new Capabilities(true, true, true);
    }

    @Override
    public ExecutionResult startExecution(ExecutionRequest request) {
        if (!START.equals(request.call().name())) return observe(request);
        var field = request.call().arguments().path("wake_on_completion");
        if (!field.isMissingNode() && !field.isBoolean())
            return new ExecutionResult(
                    ExecutionState.FAILED, null, null, "wake_on_completion must be a boolean");
        try {
            return receipt(
                    backend.delegation(request)
                            .orElseGet(
                                    () -> {
                                        var target = targets.apply(request);
                                        boolean wake =
                                                field.isMissingNode()
                                                        ? target.wakeOnCompletion()
                                                        : field.booleanValue();
                                        return backend.delegate(
                                                request,
                                                new DelegationTarget(
                                                        target.child(),
                                                        target.input(),
                                                        true,
                                                        allowCompletionWakeups && wake,
                                                        target.policy()));
                                    }));
        } catch (DurableException error) {
            return failure(error);
        }
    }

    @Override
    public ExecutionResult query(ExecutionRequest request, String handle) {
        if (START.equals(request.call().name()))
            return backend.delegation(request)
                    .map(DelegatedJobExecutor::receipt)
                    .orElseGet(ExecutionResult::missing);
        return observe(request);
    }

    @Override
    public ExecutionResult cancel(ExecutionRequest request, String handle) {
        if (START.equals(request.call().name()))
            return receipt(backend.cancelDelegation(request, null));
        return new ExecutionResult(ExecutionState.CANCELLED, handle, null, null);
    }

    private ExecutionResult observe(ExecutionRequest request) {
        var arguments = request.call().arguments();
        try {
            if (LIST.equals(request.call().name())) {
                String status = text(arguments, "status", false);
                var limit = arguments.path("limit");
                if (!limit.isMissingNode()
                        && (!limit.isIntegralNumber() || !limit.canConvertToInt()))
                    throw new DurableException(
                            DurableException.Code.INVALID, "Invalid job page size");
                return success(
                        null,
                        backend.jobs(
                                request.thread(),
                                status == null ? null : parse(TurnStatus.class, status),
                                text(arguments, "cursor", false),
                                limit.asInt(20)));
            }
            String jobId = DurableJson.text(text(arguments, "jobId", true), "jobId");
            String turnId = text(arguments, "turnId", false);
            if (turnId != null) DurableJson.text(turnId, "turnId");
            return switch (request.call().name()) {
                case GET -> success(jobId, backend.job(request.thread(), jobId, turnId));
                case CANCEL ->
                        success(
                                jobId,
                                backend.commandJob(
                                        request.thread(),
                                        new JobCommand(
                                                request.executionId(),
                                                jobId,
                                                JobAction.CANCEL,
                                                turnId,
                                                null)));
                case UPDATE -> {
                    var action = parse(JobAction.class, text(arguments, "mode", true));
                    if (action == JobAction.CANCEL
                            || (action != JobAction.ENQUEUE) != (turnId != null))
                        throw new DurableException(
                                DurableException.Code.INVALID,
                                "Use STEER or INTERRUPT with a turnId, or ENQUEUE without one");
                    yield success(
                            jobId,
                            backend.commandJob(
                                    request.thread(),
                                    new JobCommand(
                                            request.executionId(),
                                            jobId,
                                            action,
                                            turnId,
                                            Input.text(text(arguments, "message", true)))));
                }
                case AWAIT -> {
                    var timeout = arguments.path("timeoutMillis");
                    if (!timeout.isIntegralNumber() || !timeout.canConvertToLong())
                        throw new DurableException(
                                DurableException.Code.INVALID,
                                "timeoutMillis must be a positive integer");
                    yield backend.awaitJob(request, jobId, timeout.asLong());
                }
                default ->
                        throw new DurableException(
                                DurableException.Code.INVALID, "Unknown job operation");
            };
        } catch (DurableException error) {
            return failure(error);
        }
    }

    private static String text(JsonNode arguments, String field, boolean required) {
        var value = arguments.path(field);
        if (value.isMissingNode() && !required) return null;
        if (!value.isTextual() || value.textValue().isBlank())
            throw new DurableException(
                    DurableException.Code.INVALID, field + " must be non-blank text");
        return value.textValue();
    }

    private static <E extends Enum<E>> E parse(Class<E> type, String text) {
        try {
            return Enum.valueOf(type, text);
        } catch (IllegalArgumentException invalid) {
            throw new DurableException(
                    DurableException.Code.INVALID, "Invalid " + type.getSimpleName());
        }
    }

    private static ExecutionResult success(String handle, Object content) {
        return new ExecutionResult(
                ExecutionState.SUCCEEDED, handle, DurableJson.value(content), null);
    }

    private static ExecutionResult failure(DurableException error) {
        if (error.code() != DurableException.Code.INVALID
                && error.code() != DurableException.Code.NOT_FOUND
                && error.code() != DurableException.Code.CONFLICT) throw error;
        return new ExecutionResult(ExecutionState.FAILED, null, null, error.getMessage());
    }

    private static ExecutionResult receipt(DelegationView view) {
        if (view.child() == null)
            return new ExecutionResult(ExecutionState.CANCELLED, null, null, null);
        String jobId = view.parent().executionId();
        return new ExecutionResult(
                ExecutionState.SUCCEEDED,
                jobId,
                DurableJson.value(
                        Map.of("jobId", jobId, "child", view.child(), "status", "ACCEPTED")),
                null);
    }
}
