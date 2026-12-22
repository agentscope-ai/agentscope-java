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
package io.ma.managed.server.agentservice.execution.agentscope;

import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableSession;
import io.agentscope.durable.DurableTypes.HarnessSelector;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ThreadSpec;
import io.agentscope.durable.DurableTypes.ToolExecution;
import io.agentscope.durable.DurableTypes.TurnReceipt;
import io.ma.managed.server.agentservice.execution.AgentExecution;
import java.util.List;
import java.util.Optional;

/** Bridges the platform to the embedded AgentScope SDK. */
public final class AgentScopeExecution implements AgentExecution {
    private final DurableRuntime runtime;

    public AgentScopeExecution(DurableRuntime runtime) {
        this.runtime = runtime;
    }

    @Override
    public DurableSession createSession(SessionKey key, String harness) {
        return runtime.createSession(key, harness);
    }

    @Override
    public DurableSession getSession(SessionKey key) {
        return runtime.getSession(key);
    }

    @Override
    public Optional<TurnReceipt> admission(ThreadKey thread, String requestId) {
        return runtime.backend().admission(thread, requestId);
    }

    @Override
    public List<ThreadSpec> ready(List<HarnessSelector> harnesses, int limit) {
        return runtime.backend().ready(harnesses, limit);
    }

    @Override
    public ToolExecution execution(ThreadKey thread, String executionId) {
        return runtime.backend().execution(thread, executionId);
    }
}
