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

import io.agentscope.durable.DurableTypes.DelegationLink;
import io.agentscope.durable.DurableTypes.ModelStatus;
import io.agentscope.durable.DurableTypes.RunStepRef;
import io.agentscope.durable.DurableTypes.RunView;
import io.agentscope.durable.DurableTypes.StepView;
import io.agentscope.durable.DurableTypes.ToolExecutionStatus;
import io.agentscope.durable.DurableTypes.TurnBlocker;
import io.agentscope.durable.DurableTypes.TurnView;
import io.agentscope.durable.DurableTypes.WaitCondition;
import java.util.List;

/** Read-only relations observed at a single committed revision of an Agent Turn. */
public record TurnTaskGraph(
        TurnView turn,
        List<TurnBlocker> blockers,
        List<RunView> runs,
        List<StepView> steps,
        List<Model> models,
        List<Tool> tools) {
    public record Model(String id, RunStepRef origin, ModelStatus status) {}

    public record Tool(
            String callId,
            String name,
            String executionId,
            ToolExecutionStatus status,
            String phase,
            WaitCondition waiting,
            RunStepRef origin,
            boolean applied,
            RunStepRef appliedAt,
            DelegationLink child,
            String parentCallId) {}
}
