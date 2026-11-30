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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.skill.AgentSkill;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystemWithShell;
import io.agentscope.harness.agent.filesystem.model.ExecuteResponse;
import io.agentscope.harness.agent.skill.runtime.HarnessSkillEntry;
import io.agentscope.harness.agent.skill.runtime.SkillCatalog;
import io.agentscope.harness.agent.skill.runtime.SkillCredentialException;
import io.agentscope.harness.agent.skill.runtime.SkillCredentialProvider;
import io.agentscope.harness.agent.skill.runtime.SkillInvocation;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Per-invocation skill credential hook at the {@link ShellExecuteTool} boundary. */
class ShellExecuteToolSkillCredentialTest {

    private static final String SKILL_ROOT = "/workspace/skills/code-reviewer";

    @TempDir Path tempDir;

    private RecordingShellFilesystem sandbox;
    private final AtomicReference<SkillInvocation> lastInvocation = new AtomicReference<>();

    @BeforeEach
    void setUp() {
        sandbox = new RecordingShellFilesystem(tempDir);
    }

    private static String textOf(ToolResultBlock result) {
        return result.getOutput().stream()
                .filter(block -> block instanceof TextBlock)
                .map(block -> ((TextBlock) block).getText())
                .collect(Collectors.joining());
    }

    private static HarnessSkillEntry entry(String name, String filesRoot) {
        AgentSkill skill = new AgentSkill(name, "description of " + name, "instructions", Map.of());
        return new HarnessSkillEntry(skill, null, filesRoot);
    }

    private static RuntimeContext contextWith(HarnessSkillEntry... entries) {
        RuntimeContext context = RuntimeContext.builder().userId("alice").sessionId("s1").build();
        context.put(SkillCatalog.class, SkillCatalog.of(List.of(entries)));
        return context;
    }

    @Test
    void commandReferencingSkillRootResolvesAndInjectsEnvironment() {
        RuntimeContext context = contextWith(entry("code-reviewer", SKILL_ROOT));
        SkillCredentialProvider provider =
                invocation -> {
                    lastInvocation.set(invocation);
                    return Map.of("GITHUB_TOKEN", "user-token");
                };

        ToolResultBlock result =
                new ShellExecuteTool(sandbox, provider)
                        .execute(
                                context,
                                "sh '" + SKILL_ROOT + "/scripts/run.sh' target",
                                null,
                                null);

        assertEquals(ToolResultState.SUCCESS, result.getState());
        assertEquals(1, sandbox.extendedCalls);
        assertEquals(0, sandbox.plainCalls);
        assertEquals("sh '" + SKILL_ROOT + "/scripts/run.sh' target", sandbox.command);
        assertEquals(Map.of("GITHUB_TOKEN", "user-token"), sandbox.environment);

        SkillInvocation invocation = lastInvocation.get();
        assertNotNull(invocation);
        assertEquals("code-reviewer", invocation.skill().getName());
        assertEquals("code-reviewer_custom", invocation.skillId());
        assertEquals(SKILL_ROOT, invocation.filesRoot());
        assertEquals("alice", invocation.userId());
        assertSame(context, invocation.runtimeContext());
    }

    @Test
    void commandNotReferencingSkillRootDoesNotResolveCredentials() {
        RuntimeContext context = contextWith(entry("code-reviewer", SKILL_ROOT));
        AtomicInteger resolutions = new AtomicInteger();
        SkillCredentialProvider provider =
                invocation -> {
                    resolutions.incrementAndGet();
                    return Map.of("GITHUB_TOKEN", "user-token");
                };

        ToolResultBlock result =
                new ShellExecuteTool(sandbox, provider).execute(context, "ls -la", null, null);

        assertEquals(ToolResultState.SUCCESS, result.getState());
        assertEquals(0, resolutions.get());
        assertEquals(0, sandbox.extendedCalls);
        assertEquals(1, sandbox.plainCalls);
        assertNull(sandbox.environment);
    }

    @Test
    void missingCredentialsReturnToolErrorAndNeverRunTheCommand() {
        RuntimeContext context = contextWith(entry("code-reviewer", SKILL_ROOT));
        SkillCredentialProvider provider =
                invocation -> {
                    throw new SkillCredentialException(
                            "Connect your GitHub account before using this skill.");
                };

        ToolResultBlock result =
                new ShellExecuteTool(sandbox, provider)
                        .execute(context, "sh '" + SKILL_ROOT + "/scripts/run.sh'", null, null);

        assertEquals(ToolResultState.ERROR, result.getState());
        String text = textOf(result);
        assertTrue(text.contains("code-reviewer"), text);
        assertTrue(text.contains("Connect your GitHub account"), text);
        assertTrue(text.contains("Do not retry"), text);
        assertEquals(0, sandbox.plainCalls);
        assertEquals(0, sandbox.extendedCalls);
    }

    @Test
    void unexpectedProviderFailureReturnsToolErrorAndNeverRunTheCommand() {
        RuntimeContext context = contextWith(entry("code-reviewer", SKILL_ROOT));
        SkillCredentialProvider provider =
                invocation -> {
                    throw new IllegalStateException("credential store unavailable");
                };

        ToolResultBlock result =
                new ShellExecuteTool(sandbox, provider)
                        .execute(context, "sh '" + SKILL_ROOT + "/scripts/run.sh'", null, null);

        assertEquals(ToolResultState.ERROR, result.getState());
        assertTrue(textOf(result).contains("credential store unavailable"));
        assertEquals(0, sandbox.plainCalls);
        assertEquals(0, sandbox.extendedCalls);
    }

    @Test
    void malformedEnvironmentIsRejectedBeforeExecution() {
        RuntimeContext context = contextWith(entry("code-reviewer", SKILL_ROOT));
        SkillCredentialProvider invalidName = invocation -> Map.of("BAD-NAME", "value");
        SkillCredentialProvider nullValue =
                invocation -> {
                    Map<String, String> environment = new java.util.HashMap<>();
                    environment.put("GITHUB_TOKEN", null);
                    return environment;
                };

        ToolResultBlock invalidNameResult =
                new ShellExecuteTool(sandbox, invalidName)
                        .execute(context, "sh '" + SKILL_ROOT + "/scripts/run.sh'", null, null);
        ToolResultBlock nullValueResult =
                new ShellExecuteTool(sandbox, nullValue)
                        .execute(context, "sh '" + SKILL_ROOT + "/scripts/run.sh'", null, null);

        assertEquals(ToolResultState.ERROR, invalidNameResult.getState());
        assertTrue(textOf(invalidNameResult).contains("invalid environment variable name"));
        assertEquals(ToolResultState.ERROR, nullValueResult.getState());
        assertTrue(textOf(nullValueResult).contains("null value"));
        assertEquals(0, sandbox.plainCalls);
        assertEquals(0, sandbox.extendedCalls);
    }

    @Test
    void longestMatchingSkillRootWins() {
        RuntimeContext context =
                contextWith(
                        entry("x", "/workspace/skills/x"),
                        entry("x-extra", "/workspace/skills/x-extra"));
        SkillCredentialProvider provider =
                invocation -> {
                    lastInvocation.set(invocation);
                    return Map.of("TOKEN", "value");
                };

        ToolResultBlock result =
                new ShellExecuteTool(sandbox, provider)
                        .execute(
                                context, "sh /workspace/skills/x-extra/scripts/run.sh", null, null);

        assertEquals(ToolResultState.SUCCESS, result.getState());
        assertEquals("x-extra", lastInvocation.get().skill().getName());
        assertEquals("/workspace/skills/x-extra", lastInvocation.get().filesRoot());
    }

    @Test
    void workingDirectoryPrefixStillAttributesTheSkill() {
        RuntimeContext context = contextWith(entry("code-reviewer", SKILL_ROOT));
        SkillCredentialProvider provider = invocation -> Map.of("TOKEN", "value");

        ToolResultBlock result =
                new ShellExecuteTool(sandbox, provider)
                        .execute(context, "sh '" + SKILL_ROOT + "/scripts/run.sh'", "sub", null);

        assertEquals(ToolResultState.SUCCESS, result.getState());
        assertTrue(sandbox.command.startsWith("cd "), sandbox.command);
        assertTrue(
                sandbox.command.endsWith("sh '" + SKILL_ROOT + "/scripts/run.sh'"),
                sandbox.command);
        assertEquals(1, sandbox.extendedCalls);
    }

    @Test
    void workspaceRelativeSpellingOfTheSkillRootStillAttributesTheSkill() {
        RuntimeContext context = contextWith(entry("code-reviewer", SKILL_ROOT));
        SkillCredentialProvider provider = invocation -> Map.of("TOKEN", "value");

        ToolResultBlock relativePath =
                new ShellExecuteTool(sandbox, provider)
                        .execute(context, "sh skills/code-reviewer/scripts/run.sh", null, null);
        ToolResultBlock workingDirectory =
                new ShellExecuteTool(sandbox, provider)
                        .execute(context, "./scripts/run.sh", "skills/code-reviewer", null);

        assertEquals(ToolResultState.SUCCESS, relativePath.getState());
        assertEquals(ToolResultState.SUCCESS, workingDirectory.getState());
        assertEquals(
                ShellExecuteTool.commandWithWorkingDirectory(
                        "skills/code-reviewer", "./scripts/run.sh", isWindowsHost()),
                sandbox.command);
        assertEquals(2, sandbox.extendedCalls);
    }

    private static boolean isWindowsHost() {
        return System.getProperty("os.name").toLowerCase().contains("win");
    }

    @Test
    void noProviderKeepsPlainExecutionEvenForSkillCommands() {
        RuntimeContext context = contextWith(entry("code-reviewer", SKILL_ROOT));

        ToolResultBlock result =
                new ShellExecuteTool(sandbox)
                        .execute(context, "sh '" + SKILL_ROOT + "/scripts/run.sh'", null, null);

        assertEquals(ToolResultState.SUCCESS, result.getState());
        assertEquals(1, sandbox.plainCalls);
        assertEquals(0, sandbox.extendedCalls);
    }

    private static final class RecordingShellFilesystem extends LocalFilesystemWithShell {

        private String command;
        private Integer timeoutSeconds;
        private Map<String, String> environment;
        private int plainCalls;
        private int extendedCalls;
        private ExecuteResponse response = new ExecuteResponse("ok", 0, false);

        private RecordingShellFilesystem(Path root) {
            super(root);
        }

        @Override
        public ExecuteResponse execute(
                RuntimeContext runtimeContext, String command, Integer timeoutSeconds) {
            plainCalls++;
            this.command = command;
            this.timeoutSeconds = timeoutSeconds;
            return response;
        }

        @Override
        public ExecuteResponse execute(
                RuntimeContext runtimeContext,
                String command,
                Integer timeoutSeconds,
                Map<String, String> environment) {
            extendedCalls++;
            this.command = command;
            this.timeoutSeconds = timeoutSeconds;
            this.environment = environment;
            return response;
        }
    }
}
