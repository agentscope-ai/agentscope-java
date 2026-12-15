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

    /** User decisions about pending tool calls. These do not settle the step. */
    record Confirmations(List<ConfirmResult> results) implements SopInput {
        public Confirmations {
            results = List.copyOf(results);
            if (results.isEmpty()) {
                throw new IllegalArgumentException("At least one confirmation is required");
            }
        }
    }

    /** Results of externally executed tools, identified by their original call IDs. */
    record ExternalResults(List<ToolResultBlock> results) implements SopInput {
        public ExternalResults {
            results = List.copyOf(results);
            if (results.isEmpty()) {
                throw new IllegalArgumentException("At least one external tool result is required");
            }
            if (results.stream().anyMatch(ToolResultBlock::isSuspended)) {
                throw new IllegalArgumentException("A suspended tool has no external result yet");
            }
        }
    }

    /** Abandon the current attempt without recording a verdict. */
    record Interrupt() implements SopInput {}
}
