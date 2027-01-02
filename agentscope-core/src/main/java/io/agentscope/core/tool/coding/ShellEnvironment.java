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
package io.agentscope.core.tool.coding;

import java.util.HashMap;
import java.util.Map;

/**
 * Immutable per-CLI environment variables overlaid on a shell process.
 *
 * <p>Each key is a CLI type (for example {@code "git"} or {@code "npm"}), and each value is the
 * variables for that CLI. Hosts attach the environment to a call through {@link
 * io.agentscope.core.agent.RuntimeContext}:
 *
 * <pre>{@code
 * RuntimeContext ctx = RuntimeContext.builder()
 *         .put(ShellEnvironment.class, new ShellEnvironment(Map.of(
 *                 "git", Map.of("FOO", "bar"),
 *                 "npm", Map.of("BAZ", "qux"))))
 *         .build();
 * }</pre>
 *
 * <p>{@link ShellCommandTool} overlays each CLI's variables into {@link
 * ProcessBuilder#environment()} on top of the inherited process environment when the command
 * contains that CLI type, so entries with the same name override inherited values.
 *
 * <p><b>Scope:</b> Variables are set on the shell process that runs the whole command line
 * ({@code cmd.exe /c} on Windows, {@code sh -c} elsewhere), not on the matched CLI alone. Once a
 * CLI type matches, every command and child process in that shell invocation inherits its
 * variables.
 */
public record ShellEnvironment(Map<String, Map<String, String>> cliEnvironment) {

    public ShellEnvironment {
        cliEnvironment =
                cliEnvironment == null || cliEnvironment.isEmpty()
                        ? Map.of()
                        : copyCliEnvironment(cliEnvironment);
    }

    private static Map<String, Map<String, String>> copyCliEnvironment(
            Map<String, Map<String, String>> cliEnvironment) {
        Map<String, Map<String, String>> copiedEnvironment = new HashMap<>();
        for (Map.Entry<String, Map<String, String>> cliEntry : cliEnvironment.entrySet()) {
            String cliType = cliEntry.getKey();
            if (cliType == null || cliType.isEmpty()) {
                throw new IllegalArgumentException("CLI type must not be null or empty");
            }
            Map<String, String> cliVariables = cliEntry.getValue();
            if (cliVariables == null) {
                throw new IllegalArgumentException(
                        "Environment variables must not be null for CLI type: " + cliType);
            }
            if (!cliVariables.isEmpty()) {
                copiedEnvironment.put(cliType, copyCliVariables(cliVariables));
            }
        }
        return Map.copyOf(copiedEnvironment);
    }

    private static Map<String, String> copyCliVariables(Map<String, String> cliVariables) {
        for (Map.Entry<String, String> variableEntry : cliVariables.entrySet()) {
            String variableName = variableEntry.getKey();
            if (variableName == null || variableName.isEmpty()) {
                throw new IllegalArgumentException(
                        "Environment variable name must not be null or empty");
            }
            if (variableEntry.getValue() == null) {
                throw new IllegalArgumentException(
                        "Environment variable value must not be null: " + variableName);
            }
        }
        return Map.copyOf(cliVariables);
    }
}
