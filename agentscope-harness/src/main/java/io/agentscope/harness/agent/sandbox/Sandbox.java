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
package io.agentscope.harness.agent.sandbox;

import io.agentscope.core.agent.RuntimeContext;
import java.io.InputStream;
import java.util.Map;

/**
 * An active sandbox with a fully isolated workspace.
 *
 * <p>Lifecycle:
 * <ol>
 *   <li>Acquire via {@link SandboxClient#create} (new) or {@link SandboxClient#resume} (existing)
 *   <li>Call {@link #start()} — initializes or restores the workspace
 *   <li>Use {@link #exec} for command execution, {@link #persistWorkspace}/{@link #hydrateWorkspace}
 *       for archive operations
 *   <li>Call {@link #stop()} — persists the snapshot (does NOT destroy resources)
 *   <li>Call {@link #shutdown()} — destroys backend resources (tmpdir, container)
 *   <li>Or use {@link #close()} which calls stop + shutdown in sequence
 * </ol>
 *
 * <p>The distinction between {@code stop()} and {@code shutdown()} is critical:
 * <ul>
 *   <li>{@code stop()}: persist snapshot only — safe for both self-managed and user-managed
 *       sandboxes</li>
 *   <li>{@code shutdown()}: destroy backend resources — only called on self-managed sandboxes</li>
 * </ul>
 */
public interface Sandbox extends AutoCloseable {

    void start() throws Exception;

    void stop() throws Exception;

    default void shutdown() throws Exception {
        // no-op by default
    }

    @Override
    void close() throws Exception;

    boolean isRunning();

    /**
     * Returns the current serializable state of this sandbox.
     *
     * @return state (may be modified by lifecycle methods)
     */
    SandboxState getState();

    /**
     * Runs a shell command in the sandbox workspace.
     *
     * @param runtimeContext per-call agent context (session, user, attributes); may be {@code null}
     * @param command shell command
     * @param timeoutSeconds max wait in seconds; {@code null} for implementation default.
     *     {@code 0} is implementation-specific: it may mean no deadline (E2B) or an
     *     immediate timeout (Docker)
     */
    ExecResult exec(RuntimeContext runtimeContext, String command, Integer timeoutSeconds)
            throws Exception;

    /**
     * Runs a shell command with a per-invocation environment.
     *
     * <p>The environment applies to this command only. It must not be persisted into the sandbox
     * configuration, the workspace, or a snapshot, and the next {@code exec} must start without it.
     * Backends that support a native per-command environment (for example {@code docker exec -e})
     * should override this method so values never appear in the command text. Backends that do not
     * override it inherit the harness fallback (a shell {@code env} prefix) through {@link
     * AbstractBaseSandbox}; direct implementations that support neither should leave the default,
     * which refuses a non-empty environment instead of silently running a command without its
     * credentials.
     *
     * @param runtimeContext per-call agent context (session, user, attributes); may be {@code null}
     * @param command shell command
     * @param timeoutSeconds max wait in seconds; {@code null} for implementation default
     * @param environment extra environment variables for this command only; {@code null} or empty
     *     for none
     * @throws UnsupportedOperationException when the environment is non-empty and this backend
     *     cannot scope it to one command
     */
    default ExecResult exec(
            RuntimeContext runtimeContext,
            String command,
            Integer timeoutSeconds,
            Map<String, String> environment)
            throws Exception {
        if (environment == null || environment.isEmpty()) {
            return exec(runtimeContext, command, timeoutSeconds);
        }
        throw new UnsupportedOperationException(
                "Per-invocation environment is not supported by " + getClass().getName());
    }

    InputStream persistWorkspace() throws Exception;

    void hydrateWorkspace(InputStream archive) throws Exception;
}
