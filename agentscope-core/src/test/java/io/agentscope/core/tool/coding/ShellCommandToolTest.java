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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.ToolExecutionContext;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ShellCommandToolTest {

    @TempDir Path tempDir;

    @Test
    void defaultConstructorRejectsCommands() {
        assertTrue(execute(new ShellCommandTool(), "echo marker").contains("SecurityError"));
    }

    @Test
    void whitelistedCommandExecutesWithoutApproval() {
        ShellCommandTool tool =
                new ShellCommandTool(
                        Set.of("echo"),
                        command -> {
                            throw new AssertionError(
                                    "A literal whitelisted command needs no approval");
                        });

        String result = execute(tool, "echo marker");

        assertTrue(result.contains("<returncode>0</returncode>"), result);
        assertTrue(result.contains("marker"), result);
    }

    @Test
    void redirectionWithoutCallbackCannotWriteFile() {
        ShellCommandTool tool = new ShellCommandTool(tempDir.toString(), Set.of("echo"), null);

        assertTrue(execute(tool, "echo marker > marker.txt").contains("SecurityError"));
        assertFalse(Files.exists(tempDir.resolve("marker.txt")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void redirectionRequiresApprovalBeforeExecution(boolean approved) throws IOException {
        AtomicReference<String> requested = new AtomicReference<>();
        ShellCommandTool tool =
                new ShellCommandTool(
                        tempDir.toString(),
                        Set.of("echo"),
                        command -> {
                            requested.set(command);
                            return approved;
                        });
        String command = "echo marker > marker.txt";

        String result = execute(tool, command);

        assertEquals(command, requested.get());
        assertEquals(approved, Files.exists(tempDir.resolve("marker.txt")));
        if (approved) {
            assertTrue(result.contains("<returncode>0</returncode>"), result);
            assertEquals("marker", Files.readString(tempDir.resolve("marker.txt")).trim());
        } else {
            assertTrue(result.contains("SecurityError"), result);
        }
    }

    @Test
    void emptyWhitelistCanUseExplicitApproval() {
        AtomicReference<String> requested = new AtomicReference<>();
        ShellCommandTool tool =
                new ShellCommandTool(
                        null,
                        command -> {
                            requested.set(command);
                            return true;
                        });

        String result = execute(tool, "echo marker");

        assertEquals("echo marker", requested.get());
        assertTrue(result.contains("<returncode>0</returncode>"), result);
    }

    @Test
    void clearingWhitelistRequiresApprovalAgain() {
        ShellCommandTool tool = new ShellCommandTool(Set.of("echo"));
        tool.clearAllowedCommands();

        assertTrue(execute(tool, "echo marker").contains("SecurityError"));
    }

    @Test
    void failedApprovalDoesNotExecute() {
        ShellCommandTool nullApproval =
                new ShellCommandTool(tempDir.toString(), Set.of("echo"), command -> null);
        ShellCommandTool failingApproval =
                new ShellCommandTool(
                        tempDir.toString(),
                        Set.of("echo"),
                        command -> {
                            throw new IllegalStateException("Approval unavailable");
                        });

        assertTrue(execute(nullApproval, "echo marker > marker.txt").contains("SecurityError"));
        assertTrue(execute(failingApproval, "echo marker > marker.txt").contains("SecurityError"));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void windowsQuoteStrippingCannotBypassApproval() {
        ShellCommandTool tool = new ShellCommandTool(tempDir.toString(), Set.of("echo"), null);

        String result = execute(tool, "\"echo\" \"literal & echo marker > marker.txt\"");

        assertTrue(result.contains("SecurityError"), result);
        assertFalse(Files.exists(tempDir.resolve("marker.txt")));
    }

    @ParameterizedTest
    @EnabledOnOs(OS.WINDOWS)
    @ValueSource(strings = {"marker > marker.txt", "marker < marker.txt", "marker ( ) & |"})
    void windowsQuotedOperatorsRemainLiteral(String argument) {
        ShellCommandTool tool = new ShellCommandTool(tempDir.toString(), Set.of("echo"), null);

        String result = execute(tool, "echo \"" + argument + "\"");

        assertTrue(result.contains("<returncode>0</returncode>"), result);
        assertTrue(result.contains(argument), result);
        assertFalse(Files.exists(tempDir.resolve("marker.txt")));
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void substitutionCannotWriteFileWithoutApproval() {
        ShellCommandTool tool = new ShellCommandTool(tempDir.toString(), Set.of("echo"), null);

        String result = execute(tool, "echo \"$(touch marker.txt)\"");

        assertTrue(result.contains("SecurityError"), result);
        assertFalse(Files.exists(tempDir.resolve("marker.txt")));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void windowsRuntimeContextEnvironmentIsInjectedIntoCommand() {
        String result =
                executeWithEnvironment(
                        new ShellEnvironment(
                                Map.of("echo", Map.of("AGENTSCOPE_TEST_ENV", "injected"))),
                        "echo %AGENTSCOPE_TEST_ENV%");

        assertTrue(result.contains("<returncode>0</returncode>"), result);
        assertTrue(result.contains("injected"), result);
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void unixRuntimeContextEnvironmentIsInjectedIntoCommand() {
        String result =
                executeWithEnvironment(
                        new ShellEnvironment(
                                Map.of("echo", Map.of("AGENTSCOPE_TEST_ENV", "injected"))),
                        "echo $AGENTSCOPE_TEST_ENV");

        assertTrue(result.contains("<returncode>0</returncode>"), result);
        assertTrue(result.contains("injected"), result);
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void windowsRuntimeContextEnvironmentOverridesInheritedVariable() {
        String inheritedPath = System.getenv("PATH");
        String marker = "agentscope-injected-path-marker";
        String result =
                executeWithEnvironment(
                        new ShellEnvironment(Map.of("set", Map.of("PATH", marker))), "set PATH");

        assertTrue(result.contains("<returncode>0</returncode>"), result);
        assertTrue(result.contains(marker), result);
        if (inheritedPath != null && !inheritedPath.isEmpty()) {
            assertFalse(result.contains(inheritedPath), result);
        }
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void unixRuntimeContextEnvironmentOverridesInheritedVariable() {
        String inheritedPath = System.getenv("PATH");
        String marker = "agentscope-injected-path-marker";
        String result =
                executeWithEnvironment(
                        new ShellEnvironment(Map.of("echo", Map.of("PATH", marker))),
                        "echo \"$PATH\"");

        assertTrue(result.contains("<returncode>0</returncode>"), result);
        assertTrue(result.contains(marker), result);
        if (inheritedPath != null && !inheritedPath.isEmpty()) {
            assertFalse(result.contains(inheritedPath), result);
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void windowsRuntimeContextTypedEnvironmentWinsOverToolExecutionContext() {
        String result =
                executeWithTypedAndLegacyEnvironment(
                        new ShellEnvironment(
                                Map.of("echo", Map.of("AGENTSCOPE_TEST_ENV", "from-typed"))),
                        new ShellEnvironment(
                                Map.of("echo", Map.of("AGENTSCOPE_TEST_ENV", "from-legacy"))),
                        "echo %AGENTSCOPE_TEST_ENV%");

        assertTrue(result.contains("<returncode>0</returncode>"), result);
        assertTrue(result.contains("from-typed"), result);
        assertFalse(result.contains("from-legacy"), result);
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void unixRuntimeContextTypedEnvironmentWinsOverToolExecutionContext() {
        String result =
                executeWithTypedAndLegacyEnvironment(
                        new ShellEnvironment(
                                Map.of("echo", Map.of("AGENTSCOPE_TEST_ENV", "from-typed"))),
                        new ShellEnvironment(
                                Map.of("echo", Map.of("AGENTSCOPE_TEST_ENV", "from-legacy"))),
                        "echo $AGENTSCOPE_TEST_ENV");

        assertTrue(result.contains("<returncode>0</returncode>"), result);
        assertTrue(result.contains("from-typed"), result);
        assertFalse(result.contains("from-legacy"), result);
    }

    @Test
    void runtimeContextEmptyEnvironmentLeavesCommandUnaffected() {
        ShellCommandTool tool = new ShellCommandTool(null, command -> true);
        RuntimeContext context =
                RuntimeContext.builder()
                        .put(ShellEnvironment.class, new ShellEnvironment(Map.of()))
                        .build();

        String result = callAsync(tool, "echo marker", context);

        assertTrue(result.contains("<returncode>0</returncode>"), result);
        assertTrue(result.contains("marker"), result);
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void windowsExecuteShellCommandOverloadAppliesEnvironment() {
        String text = executeShellCommandWithEnvironment("echo %AGENTSCOPE_TEST_ENV%");

        assertTrue(text.contains("<returncode>0</returncode>"), text);
        assertTrue(text.contains("direct"), text);
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void unixExecuteShellCommandOverloadAppliesEnvironment() {
        String text = executeShellCommandWithEnvironment("echo $AGENTSCOPE_TEST_ENV");

        assertTrue(text.contains("<returncode>0</returncode>"), text);
        assertTrue(text.contains("direct"), text);
    }

    @Test
    void callAsyncWithoutRuntimeContextExecutesCommand() {
        ShellCommandTool tool = new ShellCommandTool(null, command -> true);

        String result = callAsync(tool, "echo marker", null);

        assertTrue(result.contains("<returncode>0</returncode>"), result);
        assertTrue(result.contains("marker"), result);
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void windowsToolExecutionContextEnvironmentIsInjectedIntoCommand() {
        String result =
                executeWithLegacyEnvironment(
                        new ShellEnvironment(
                                Map.of("echo", Map.of("AGENTSCOPE_TEST_ENV", "fallback"))),
                        "echo %AGENTSCOPE_TEST_ENV%");

        assertTrue(result.contains("<returncode>0</returncode>"), result);
        assertTrue(result.contains("fallback"), result);
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void unixToolExecutionContextEnvironmentIsInjectedIntoCommand() {
        String result =
                executeWithLegacyEnvironment(
                        new ShellEnvironment(
                                Map.of("echo", Map.of("AGENTSCOPE_TEST_ENV", "fallback"))),
                        "echo $AGENTSCOPE_TEST_ENV");

        assertTrue(result.contains("<returncode>0</returncode>"), result);
        assertTrue(result.contains("fallback"), result);
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void windowsRuntimeContextEnvironmentAppliesOnlyMatchingCliVariables() {
        String result =
                executeWithEnvironment(
                        new ShellEnvironment(
                                Map.of(
                                        "echo", Map.of("AGENTSCOPE_TEST_ENV", "echo-env"),
                                        "git", Map.of("AGENTSCOPE_TEST_ENV", "git-env"))),
                        "echo %AGENTSCOPE_TEST_ENV%");

        assertTrue(result.contains("<returncode>0</returncode>"), result);
        assertTrue(result.contains("echo-env"), result);
        assertFalse(result.contains("git-env"), result);
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void unixRuntimeContextEnvironmentAppliesOnlyMatchingCliVariables() {
        String result =
                executeWithEnvironment(
                        new ShellEnvironment(
                                Map.of(
                                        "echo", Map.of("AGENTSCOPE_TEST_ENV", "echo-env"),
                                        "git", Map.of("AGENTSCOPE_TEST_ENV", "git-env"))),
                        "echo $AGENTSCOPE_TEST_ENV");

        assertTrue(result.contains("<returncode>0</returncode>"), result);
        assertTrue(result.contains("echo-env"), result);
        assertFalse(result.contains("git-env"), result);
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void windowsRuntimeContextCliEnvironmentSupportsMultipleVariables() {
        ShellEnvironment environment =
                new ShellEnvironment(
                        Map.of(
                                "echo",
                                Map.of(
                                        "AGENTSCOPE_TEST_ENV_A", "one",
                                        "AGENTSCOPE_TEST_ENV_B", "two")));
        String first = executeWithEnvironment(environment, "echo %AGENTSCOPE_TEST_ENV_A%");
        String second = executeWithEnvironment(environment, "echo %AGENTSCOPE_TEST_ENV_B%");

        assertTrue(first.contains("<returncode>0</returncode>"), first);
        assertTrue(first.contains("one"), first);
        assertTrue(second.contains("<returncode>0</returncode>"), second);
        assertTrue(second.contains("two"), second);
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void unixRuntimeContextCliEnvironmentSupportsMultipleVariables() {
        ShellEnvironment environment =
                new ShellEnvironment(
                        Map.of(
                                "echo",
                                Map.of(
                                        "AGENTSCOPE_TEST_ENV_A", "one",
                                        "AGENTSCOPE_TEST_ENV_B", "two")));
        String first = executeWithEnvironment(environment, "echo $AGENTSCOPE_TEST_ENV_A");
        String second = executeWithEnvironment(environment, "echo $AGENTSCOPE_TEST_ENV_B");

        assertTrue(first.contains("<returncode>0</returncode>"), first);
        assertTrue(first.contains("one"), first);
        assertTrue(second.contains("<returncode>0</returncode>"), second);
        assertTrue(second.contains("two"), second);
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void windowsRuntimeContextEnvironmentMatchesCliTypeInArguments() {
        String result =
                executeWithEnvironment(
                        new ShellEnvironment(
                                Map.of("git", Map.of("AGENTSCOPE_TEST_ENV", "git-arg"))),
                        "echo git %AGENTSCOPE_TEST_ENV%");

        assertTrue(result.contains("<returncode>0</returncode>"), result);
        assertTrue(result.contains("git-arg"), result);
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void unixRuntimeContextEnvironmentMatchesCliTypeInArguments() {
        String result =
                executeWithEnvironment(
                        new ShellEnvironment(
                                Map.of("git", Map.of("AGENTSCOPE_TEST_ENV", "git-arg"))),
                        "echo git $AGENTSCOPE_TEST_ENV");

        assertTrue(result.contains("<returncode>0</returncode>"), result);
        assertTrue(result.contains("git-arg"), result);
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void windowsRuntimeContextEnvironmentMatchesCliTypeCaseSensitively() {
        String result =
                executeWithEnvironment(
                        new ShellEnvironment(
                                Map.of("ECHO", Map.of("AGENTSCOPE_TEST_ENV", "upper-miss"))),
                        "echo %AGENTSCOPE_TEST_ENV%");

        assertTrue(result.contains("<returncode>0</returncode>"), result);
        assertFalse(result.contains("upper-miss"), result);
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void unixRuntimeContextEnvironmentMatchesCliTypeCaseSensitively() {
        String result =
                executeWithEnvironment(
                        new ShellEnvironment(
                                Map.of("ECHO", Map.of("AGENTSCOPE_TEST_ENV", "upper-miss"))),
                        "echo $AGENTSCOPE_TEST_ENV");

        assertTrue(result.contains("<returncode>0</returncode>"), result);
        assertFalse(result.contains("upper-miss"), result);
    }

    private static String execute(ShellCommandTool tool, String command) {
        ToolResultBlock result = tool.executeShellCommand(command, 5).block(Duration.ofSeconds(10));
        return ((TextBlock) result.getOutput().get(0)).getText();
    }

    private static String callAsync(
            ShellCommandTool tool, String command, RuntimeContext runtimeContext) {
        Map<String, Object> input = Map.of("command", command);
        ToolCallParam.Builder builder =
                ToolCallParam.builder()
                        .toolUseBlock(
                                ToolUseBlock.builder()
                                        .id("env-test-call")
                                        .name(tool.getName())
                                        .input(input)
                                        .build())
                        .input(input);
        if (runtimeContext != null) {
            builder.runtimeContext(runtimeContext);
        }
        ToolResultBlock result = tool.callAsync(builder.build()).block(Duration.ofSeconds(10));
        return ((TextBlock) result.getOutput().get(0)).getText();
    }

    private static String executeWithEnvironment(ShellEnvironment environment, String command) {
        ShellCommandTool tool = new ShellCommandTool(null, ignored -> true);
        RuntimeContext context =
                RuntimeContext.builder().put(ShellEnvironment.class, environment).build();
        return callAsync(tool, command, context);
    }

    @SuppressWarnings("deprecation")
    private static String executeWithLegacyEnvironment(
            ShellEnvironment environment, String command) {
        ShellCommandTool tool = new ShellCommandTool(null, ignored -> true);
        RuntimeContext context =
                RuntimeContext.builder()
                        .toolExecutionContext(
                                ToolExecutionContext.builder()
                                        .register(ShellEnvironment.class, environment)
                                        .build())
                        .build();
        return callAsync(tool, command, context);
    }

    @SuppressWarnings("deprecation")
    private static String executeWithTypedAndLegacyEnvironment(
            ShellEnvironment typed, ShellEnvironment legacy, String command) {
        ShellCommandTool tool = new ShellCommandTool(null, ignored -> true);
        RuntimeContext context =
                RuntimeContext.builder()
                        .put(ShellEnvironment.class, typed)
                        .toolExecutionContext(
                                ToolExecutionContext.builder()
                                        .register(ShellEnvironment.class, legacy)
                                        .build())
                        .build();
        return callAsync(tool, command, context);
    }

    private static String executeShellCommandWithEnvironment(String command) {
        ShellCommandTool tool = new ShellCommandTool(null, ignored -> true);
        ShellEnvironment environment =
                new ShellEnvironment(Map.of("echo", Map.of("AGENTSCOPE_TEST_ENV", "direct")));

        ToolResultBlock result =
                tool.executeShellCommand(command, 5, null, environment)
                        .block(Duration.ofSeconds(10));
        return ((TextBlock) result.getOutput().get(0)).getText();
    }
}
