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

import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import reactor.core.publisher.Mono;

/** An application-owned handoff for one approved tool invocation in an acting batch. */
@FunctionalInterface
public interface ToolCallOffload {
    /** RuntimeContext key for calls paired with an acting middleware's timeout placeholders. */
    String PLACEHOLDER_CALLS_CONTEXT_KEY = "agentscope.tool.placeholderCalls";

    /**
     * Accept the prepared execution and return the result to put in this turn. The implementation
     * owns its subscription once accepted. The execution retains toolkit validation, interceptors,
     * scheduling, timeout and retry. Background chunks are not emitted into the original turn.
     */
    Mono<ToolResultBlock> submit(Mono<ToolResultBlock> execution);

    /** Identifies a tool use across argument normalization and permission evaluation. */
    record Key(String id, String name) {
        public Key(ToolUseBlock call) {
            this(call.getId(), call.getName());
        }
    }
}
