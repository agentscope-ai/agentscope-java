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

import static io.agentscope.harness.agent.tool.ToolResultAssertions.assertErrorKind;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolErrorKind;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.workspace.WorkspaceConstants;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class MemorySaveToolTest {

    private static final RuntimeContext RT = RuntimeContext.empty();

    private static String textOf(ToolResultBlock result) {
        return result.getOutput().stream()
                .filter(b -> b instanceof TextBlock)
                .map(b -> ((TextBlock) b).getText())
                .collect(Collectors.joining());
    }

    @Test
    void rejectsHistoryCompactionPlaceholderInsteadOfPersistingIt() {
        WorkspaceManager workspaceManager = mock(WorkspaceManager.class);
        MemorySaveTool tool = new MemorySaveTool(workspaceManager);

        ToolResultBlock result =
                tool.memorySave(
                        RT,
                        "<<AGENTSCOPE_HISTORY_ARG_OMITTED original_chars=4096>> (history view only;"
                                + " original tool call already executed with full argument and"
                                + " disk files are intact)");

        assertEquals(ToolResultState.ERROR, result.getState());
        assertErrorKind(result, ToolErrorKind.INVALID_ARGUMENT, WorkspaceConstants.MEMORY_MD);
        assertTrue(
                textOf(result).contains("history compaction omission placeholder"), textOf(result));
        verifyNoInteractions(workspaceManager);
    }

    @Test
    void persistsNormalMemoryContent() {
        WorkspaceManager workspaceManager = mock(WorkspaceManager.class);
        MemorySaveTool tool = new MemorySaveTool(workspaceManager);

        ToolResultBlock result = tool.memorySave(RT, "- [user] prefers dark mode");

        assertEquals(ToolResultState.SUCCESS, result.getState());
        verify(workspaceManager)
                .appendMemoryFileUtf8(eq(RT), eq(WorkspaceConstants.MEMORY_MD), anyString());
        verify(workspaceManager, times(2)).appendMemoryFileUtf8(eq(RT), anyString(), anyString());
    }

    @Test
    void rejectsConfiguredCustomTruncationTextAndPersistsNormalContent() {
        WorkspaceManager workspaceManager = mock(WorkspaceManager.class);
        CompactionConfig.TruncateArgsConfig customConfig =
                CompactionConfig.TruncateArgsConfig.builder()
                        .truncationText("...[custom history omission marker for tests]")
                        .build();
        MemorySaveTool tool = new MemorySaveTool(workspaceManager, customConfig);

        ToolResultBlock rejected =
                tool.memorySave(RT, "- [user] fact\n[custom history omission marker for tests]");
        assertEquals(ToolResultState.ERROR, rejected.getState());
        assertErrorKind(rejected, ToolErrorKind.INVALID_ARGUMENT, WorkspaceConstants.MEMORY_MD);
        assertTrue(textOf(rejected).contains("history compaction omission placeholder"));
        verifyNoInteractions(workspaceManager);

        String normal = "- [observed] note: omitted empty rows; preview [truncated]";
        ToolResultBlock allowed = tool.memorySave(RT, normal);
        assertEquals(ToolResultState.SUCCESS, allowed.getState());
        verify(workspaceManager, times(2)).appendMemoryFileUtf8(eq(RT), anyString(), anyString());
    }
}
