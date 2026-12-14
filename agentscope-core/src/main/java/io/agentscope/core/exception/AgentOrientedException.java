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
package io.agentscope.core.exception;

/**
 * Base class for runtime exceptions intended to be captured and surfaced to the agent so it can
 * handle or recover from the error during execution.
 *
 * <p>This type models exception audience at the framework level and is orthogonal to {@link
 * io.agentscope.core.message.ToolErrorKind} and tool-result error metadata payloads.
 */
public class AgentOrientedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * Creates a new agent-oriented exception with the given detail message.
     *
     * @param message the detail message
     */
    public AgentOrientedException(String message) {
        super(message);
    }

    /**
     * Creates a new agent-oriented exception with the given detail message and cause.
     *
     * @param message the detail message
     * @param cause   the underlying cause
     */
    public AgentOrientedException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * Creates a new agent-oriented exception with the given cause.
     *
     * @param cause the underlying cause
     */
    public AgentOrientedException(Throwable cause) {
        super(cause);
    }
}
