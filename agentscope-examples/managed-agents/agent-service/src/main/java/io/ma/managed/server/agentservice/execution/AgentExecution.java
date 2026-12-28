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
package io.ma.managed.server.agentservice.execution;

import io.agentscope.durable.DurableSession;
import io.agentscope.durable.DurableTypes.HarnessSelector;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ThreadSpec;
import io.agentscope.durable.DurableTypes.ToolExecution;
import io.agentscope.durable.DurableTypes.TurnReceipt;
import java.util.List;
import java.util.Optional;

/** Platform-facing session operations and execution facts. No engine or backend handle escapes. */
public interface AgentExecution {
    DurableSession createSession(SessionKey key, String harness);

    DurableSession getSession(SessionKey key);

    Optional<TurnReceipt> admission(ThreadKey thread, String requestId);

    List<ThreadSpec> ready(List<HarnessSelector> harnesses, int limit);

    ToolExecution execution(ThreadKey thread, String executionId);
}
