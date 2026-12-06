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
package io.agentscope.durable.worker;

import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.Executor;

/**
 * Brain-side local endpoint backed by a colocated {@link WorkerRuntime}.
 *
 * <p>Instances are borrowed from {@link WorkerRuntime#localExecutor()}; close the owning runtime to
 * stop Hands execution.
 */
public final class LocalWorkerExecutor implements Executor {
    private static final Capabilities CAPABILITIES = new Capabilities(true, true, true, false);

    private final WorkerRuntime worker;

    LocalWorkerExecutor(WorkerRuntime worker) {
        this.worker = worker;
    }

    @Override
    public Capabilities capabilities() {
        return CAPABILITIES;
    }

    @Override
    public ExecutionResult startExecution(ExecutionRequest request) {
        return decision(worker.admit(request), request);
    }

    @Override
    public ExecutionResult query(ExecutionRequest request, String handle) {
        return decision(worker.queryExecution(request), request);
    }

    @Override
    public ExecutionResult cancel(ExecutionRequest request, String handle) {
        return decision(worker.cancelExecution(request), request);
    }

    private static ExecutionResult decision(ExecutionResult result, ExecutionRequest request) {
        return result.state() == ExecutionState.RUNNING
                ? new ExecutionResult(ExecutionState.PENDING, request.executionId(), null, null)
                : result;
    }
}
