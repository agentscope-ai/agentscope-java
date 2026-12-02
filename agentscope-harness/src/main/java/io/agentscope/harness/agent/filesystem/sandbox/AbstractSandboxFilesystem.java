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
package io.agentscope.harness.agent.filesystem.sandbox;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.model.ExecuteResponse;
import java.util.Map;

/**
 * Filesystem abstraction that adds shell command execution (sandbox or remote host).
 *
 * <p>Extends {@link AbstractFilesystem} with {@link #execute} and {@link #id()}.
 */
public interface AbstractSandboxFilesystem extends AbstractFilesystem {

    /**
     * Unique identifier for this filesystem/sandbox instance.
     *
     * @return id string
     */
    String id();

    /**
     * Execute a shell command in the environment backing this filesystem.
     *
     * @param runtimeContext per-call agent context; may be {@code null} when unavailable
     * @param command full shell command string to execute
     * @param timeoutSeconds maximum time in seconds to wait for the command to complete;
     *                       {@code null} uses the filesystem's default timeout
     * @return ExecuteResponse with combined output, exit code, and truncation flag; a
     *         non-successful response (see {@link ExecuteResponse#isSuccess()}) means the command
     *         did not complete successfully, so {@code output} must not be parsed as normal
     *         command output
     */
    ExecuteResponse execute(RuntimeContext runtimeContext, String command, Integer timeoutSeconds);

    /**
     * Execute a shell command with a per-invocation environment.
     *
     * <p>The environment participates in this call only: implementations must not persist it into
     * the workspace, a snapshot, the sandbox configuration, or a later command. It is used by the
     * skill credential hook to scope a resolved secret to one skill invocation.
     *
     * <p>The default refuses a non-empty environment instead of silently dropping it, so a command
     * that needs credentials never runs with them missing. Implementations that support the channel
     * override this method; {@code null} or empty {@code environment} always falls back to {@link
     * #execute(RuntimeContext, String, Integer)}.
     *
     * @param runtimeContext per-call agent context; may be {@code null} when unavailable
     * @param command full shell command string to execute
     * @param timeoutSeconds maximum time in seconds to wait for the command to complete; {@code
     *     null} uses the filesystem's default timeout
     * @param environment extra environment variables for this command only; {@code null} or empty
     *     for none
     * @return the command result, with the same contract as {@link #execute(RuntimeContext,
     *     String, Integer)}
     * @throws UnsupportedOperationException when the environment is non-empty and this filesystem
     *     cannot scope it to one command
     */
    default ExecuteResponse execute(
            RuntimeContext runtimeContext,
            String command,
            Integer timeoutSeconds,
            Map<String, String> environment) {
        if (environment == null || environment.isEmpty()) {
            return execute(runtimeContext, command, timeoutSeconds);
        }
        throw new UnsupportedOperationException(
                "Per-invocation environment is not supported by " + getClass().getName());
    }
}
