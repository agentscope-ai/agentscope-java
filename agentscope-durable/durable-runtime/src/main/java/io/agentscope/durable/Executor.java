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

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.OutputPage;
import java.util.Optional;

/**
 * Starts and controls external tool executions.
 *
 * <p>This is an execution protocol, not a component lifecycle. Implementations that own transport
 * threads use {@link ManagedExecutor}; {@link DurableRuntime} opens and closes those transports.
 */
public interface Executor extends AutoCloseable {
    record Capabilities(
            boolean idempotentStart,
            boolean lookupByExecutionId,
            boolean cancellation,
            boolean output) {
        public Capabilities(
                boolean idempotentStart, boolean lookupByExecutionId, boolean cancellation) {
            this(idempotentStart, lookupByExecutionId, cancellation, false);
        }
    }

    Capabilities capabilities();

    /**
     * Read-only validation before the first dispatch marker. Never starts an external effect.
     * Existing executions bypass this new-start check so revoked admission cannot block cleanup.
     */
    default void validateStart(ExecutionRequest request) {}

    /**
     * Prepare infrastructure before recording the first tool dispatch. May be retried after a
     * crash and must never start the tool itself.
     */
    default void prepareStart(ExecutionRequest request) {
        validateStart(request);
    }

    /** Starts or recovers the execution identified by the request. */
    ExecutionResult startExecution(ExecutionRequest request);

    /** Optional display channel for tools that produce progress while startExecution is running. */
    interface Preview {
        void progress(JsonNode detail);

        void output(OutputPage page);
    }

    default ExecutionResult startExecution(ExecutionRequest request, Preview preview) {
        return startExecution(request);
    }

    /**
     * Return NOT_FOUND only for authoritative absence. A worker may then issue another start
     * when idempotentStart is advertised and the provider has not already issued a handle. A
     * timeout, partition, or eventually consistent lookup cannot establish absence and must report
     * UNKNOWN or a transient failure. Idempotent start must suppress duplicate effects across
     * concurrent workers using the same execution ID.
     */
    ExecutionResult query(ExecutionRequest request, String handle);

    /**
     * Recover the original dispatch. A provider may finish a positively identified, prepared
     * admission. Missing evidence never authorizes a non-idempotent effect.
     */
    default Optional<ExecutionResult> recoverPrepared(ExecutionRequest request, String handle) {
        return Optional.empty();
    }

    ExecutionResult cancel(ExecutionRequest request, String handle);

    /** A provider's single observation of status and one page of its output. */
    record Observation(ExecutionResult result, OutputPage output) {}

    default Optional<Observation> observe(ExecutionRequest request, String handle, long offset) {
        return Optional.empty();
    }

    default OutputPage output(ExecutionRequest request, long offset) {
        throw new DurableException(
                DurableException.Code.INCOMPATIBLE, "Executor has no output stream");
    }

    @Override
    default void close() {}
}
