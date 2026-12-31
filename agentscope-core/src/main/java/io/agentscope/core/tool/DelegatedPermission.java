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
package io.agentscope.core.tool;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import java.util.List;
import java.util.Map;

/** A tool paused for permission inside a delegated invocation. The delegate owns the decision. */
public record DelegatedPermission(String key, List<ToolUseBlock> calls) {
    public static final String METADATA_KEY = "agentscope_delegated_permission";

    public ToolResultBlock suspend() {
        return ToolResultBlock.builder()
                .state(ToolResultState.SUSPENDED)
                .metadata(Map.of(METADATA_KEY, this))
                .build();
    }

    /** Only the invocation that dispatches the pending tools owns this batch. */
    public record Batch(Map<String, Resume> decisions) {}

    /** Decisions scoped to the original outer tool call. Empty while another delegate resumes. */
    public record Resume(DelegatedPermission request, List<ConfirmResult> results) {
        public static Resume from(RuntimeContext context) {
            ToolUseBlock call = context == null ? null : context.get(ToolUseBlock.class);
            Batch batch = context == null ? null : context.get(Batch.class);
            return call == null || batch == null ? null : batch.decisions().get(call.getId());
        }
    }
}
