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
package io.agentscope.core.middleware;

import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.AgentTool;
import java.util.Map;
import java.util.Objects;

/**
 * Input context for {@link MiddlewareBase#onCheckPermission}.
 *
 * <p>The framework passes isolated deep copies of {@code toolCall} and {@code toolInput} into the
 * permission middleware chain so mutations made while evaluating permissions cannot silently
 * corrupt the eventual tool invocation.
 *
 * @param toolCall the isolated tool-call metadata used to correlate the permission decision
 * @param tool the resolved {@link AgentTool} instance, or {@code null} if not found in the active
 *     toolkit
 * @param toolInput the isolated, parsed and schema-validated tool input map (never {@code null})
 */
public record CheckPermissionInput(
        ToolUseBlock toolCall, AgentTool tool, Map<String, Object> toolInput) {

    public CheckPermissionInput {
        Objects.requireNonNull(toolCall, "toolCall must not be null");
        toolInput = toolInput == null ? Map.of() : toolInput;
    }
}
