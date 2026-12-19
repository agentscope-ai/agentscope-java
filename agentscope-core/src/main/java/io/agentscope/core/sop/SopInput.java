/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.core.sop;

import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolResultBlock;
import java.util.List;

/** Input for starting, resuming or interrupting one SOP step attempt. */
public sealed interface SopInput {

    /** Messages handed to a new attempt, in order. */
    record Messages(List<Msg> messages) implements SopInput {
        public Messages {
            messages = List.copyOf(messages);
        }
    }

    /** User decisions for the current {@code RequireUserConfirmEvent.getReplyId()}. */
    record Confirmations(String replyId, List<ConfirmResult> results) implements SopInput {
        public Confirmations {
            requireReplyId(replyId);
            results = List.copyOf(results);
            if (results.isEmpty()) {
                throw new IllegalArgumentException("At least one confirmation is required");
            }
        }
    }

    /** External results for the current {@code RequireExternalExecutionEvent.getReplyId()}. */
    record ExternalResults(String replyId, List<ToolResultBlock> results) implements SopInput {
        public ExternalResults {
            requireReplyId(replyId);
            results = List.copyOf(results);
            if (results.isEmpty()) {
                throw new IllegalArgumentException("At least one external tool result is required");
            }
            if (results.stream().anyMatch(ToolResultBlock::isSuspended)) {
                throw new IllegalArgumentException("A suspended tool has no external result yet");
            }
        }
    }

    private static void requireReplyId(String replyId) {
        if (replyId == null || replyId.isBlank()) {
            throw new IllegalArgumentException("A pending request reply ID is required");
        }
    }

    /** Stop a live call or abandon a paused attempt, optionally targeting an exact request. */
    record Interrupt(String replyId) implements SopInput {
        public Interrupt() {
            this(null);
        }

        public Interrupt {
            if (replyId != null) requireReplyId(replyId);
        }
    }
}
