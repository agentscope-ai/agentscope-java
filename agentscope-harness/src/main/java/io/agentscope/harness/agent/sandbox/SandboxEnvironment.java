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

import java.util.Map;

/**
 * Builds a one-shot POSIX shell command carrying extra environment variables.
 *
 * <p>Used as the harness fallback for sandbox backends without a native per-command environment.
 * Values are single-quoted, so quotes, spaces and shell metacharacters pass through literally. The
 * wrapper is not appropriate for secrets that must never appear in process arguments; backends with
 * native support (Docker's {@code -e}, local {@code ProcessBuilder.environment()}) use that instead.
 */
final class SandboxEnvironment {

    private SandboxEnvironment() {}

    /**
     * Wraps {@code command} so it runs in a new {@code sh} with {@code environment} applied.
     *
     * @param command shell command to run
     * @param environment environment variables to apply to that command only
     * @return a single POSIX shell command string
     */
    static String commandWithEnvironment(String command, Map<String, String> environment) {
        StringBuilder wrapped = new StringBuilder("env");
        for (Map.Entry<String, String> variable : environment.entrySet()) {
            String name = variable.getKey();
            if (name == null || !name.matches("[A-Za-z_][A-Za-z0-9_]*")) {
                throw new IllegalArgumentException("Invalid environment variable name");
            }
            String value = variable.getValue();
            if (value == null) {
                throw new IllegalArgumentException("Null value for environment variable " + name);
            }
            wrapped.append(' ').append(shellQuote(name + "=" + value));
        }
        wrapped.append(" sh -c ").append(shellQuote(command));
        return wrapped.toString();
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }
}
