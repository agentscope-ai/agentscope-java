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
package io.ma.managed.server.agentservice.platform;

import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.OutputPage;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ToolExecution;
import io.agentscope.durable.Executor;
import io.ma.managed.server.agentservice.execution.AgentExecution;
import io.ma.managed.server.agentservice.execution.PlatformTools;
import io.ma.managed.server.agentservice.execution.TurnAdmissions;
import io.ma.managed.server.durable.ManagedProfileStore;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/** Platform policy and target routing. Admission, delivery and recovery remain Durable-owned. */
public final class ManagedToolRouter implements PlatformTools {
    private final AgentExecution runtime;
    private final ManagedProfileStore profiles;
    private final Executor children;
    private final Executor memory;
    private final TurnAdmissions admissions;
    private final Consumer<SessionKey> refreshPolicy;

    public ManagedToolRouter(
            AgentExecution runtime,
            ManagedProfileStore profiles,
            Executor children,
            Executor memory,
            TurnAdmissions admissions,
            Consumer<SessionKey> refreshPolicy) {
        this.runtime = Objects.requireNonNull(runtime);
        this.profiles = Objects.requireNonNull(profiles);
        this.children = Objects.requireNonNull(children);
        this.admissions = admissions;
        this.memory = Objects.requireNonNull(memory);
        this.refreshPolicy = Objects.requireNonNull(refreshPolicy);
    }

    @Override
    public void refreshPolicy(SessionKey session) {
        refreshPolicy.accept(session);
    }

    @Override
    public Capabilities capabilities() {
        return new Capabilities(true, true, true, true);
    }

    private ToolExecution admitted(ExecutionRequest request) {
        admissions.authorizeExecution(request);
        var fact = runtime.execution(request.thread(), request.executionId());
        if (!fact.dispatchAttempted()
                || !DurableJson.hash(fact.request()).equals(DurableJson.hash(request)))
            throw new SecurityException("Execution request is not the admitted Durable intent");
        return fact;
    }

    // The asynchronous confirmation is the operation itself. There is no external effect.
    private static final Executor REVIEW =
            new Executor() {
                public Capabilities capabilities() {
                    return new Capabilities(true, true, true);
                }

                public ExecutionResult startExecution(ExecutionRequest request) {
                    return new ExecutionResult(
                            ExecutionState.SUCCEEDED,
                            null,
                            DurableJson.value(Map.of("approved", true)),
                            null);
                }

                public ExecutionResult query(ExecutionRequest request, String handle) {
                    return startExecution(request);
                }

                public ExecutionResult cancel(ExecutionRequest request, String handle) {
                    return new ExecutionResult(ExecutionState.CANCELLED, null, null, null);
                }
            };

    private Executor target(ExecutionRequest request) {
        var profile = profiles.get(request.session());
        var tool = profile.tool(request.call().name());
        if (!"platform".equals(request.call().executor()))
            throw new SecurityException("Invalid platform Executor");
        return switch (tool.kind()) {
            case CHILD -> children;
            case MEMORY -> memory;
            case REVIEW -> REVIEW;
            default -> throw new SecurityException("Tool must use the Hands route");
        };
    }

    public ExecutionResult startExecution(ExecutionRequest request) {
        var fact = admitted(request);
        if (fact.result().state().terminal()) return fact.result();
        admissions.authorizeStart(request, refreshPolicy);
        return target(request).startExecution(request);
    }

    public ExecutionResult query(ExecutionRequest request, String handle) {
        var fact = admitted(request);
        return fact.result().state().terminal()
                ? fact.result()
                : target(request).query(request, handle);
    }

    public ExecutionResult cancel(ExecutionRequest request, String handle) {
        var fact = admitted(request);
        // Policy revocation must never prevent cleanup or confirmation of an existing effect.
        return fact.result().state().terminal()
                ? fact.result()
                : target(request).cancel(request, handle);
    }

    public OutputPage output(ExecutionRequest request, long offset) {
        admitted(request);
        if (offset != 0) throw new IllegalArgumentException("Platform tool has no byte stream");
        return new OutputPage(
                0, 0, "", 0, target(request).query(request, null).state().terminal(), null);
    }
}
