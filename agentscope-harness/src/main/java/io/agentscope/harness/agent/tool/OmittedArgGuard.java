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
package io.agentscope.harness.agent.tool;

import io.agentscope.core.message.ToolErrorKind;
import io.agentscope.core.message.ToolErrorMetadata;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;

/**
 * Shared guard rejecting tool arguments that echo a history-compaction omission placeholder back
 * into write or shell execution tools.
 */
final class OmittedArgGuard {

    private OmittedArgGuard() {}

    static ToolResultBlock rejectIfPlaceholder(
            String value,
            CompactionConfig.TruncateArgsConfig truncateArgsConfig,
            String toolName,
            String paramName,
            String errorScope,
            String recoveryGuidance) {
        if (!CompactionConfig.TruncateArgsConfig.containsOmittedArgPlaceholder(
                value, truncateArgsConfig)) {
            return null;
        }
        String message =
                "Refusing to execute '"
                        + toolName
                        + "': parameter '"
                        + paramName
                        + "' contains a history compaction omission placeholder instead of real"
                        + " input. "
                        + recoveryGuidance;
        return ToolResultBlock.error(message)
                .withMetadata(
                        errorScope == null
                                ? ToolErrorMetadata.of(ToolErrorKind.INVALID_ARGUMENT)
                                : ToolErrorMetadata.of(ToolErrorKind.INVALID_ARGUMENT, errorScope));
    }
}
