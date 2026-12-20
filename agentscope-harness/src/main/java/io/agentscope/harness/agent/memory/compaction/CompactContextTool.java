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
package io.agentscope.harness.agent.memory.compaction;

import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.tool.Tool;
import java.util.ArrayList;
import java.util.List;

/** The recorded tool result is the request, so parallel calls need no shared mutable flag. */
public final class CompactContextTool {
    private static final String NAME = "compact_context";
    private static final String PENDING = "pending: compact_context";

    @Tool(
            name = NAME,
            prunable = false,
            evictable = false,
            description =
                    "Request compaction of earlier conversation at a completed subtask boundary."
                        + " After this tool batch, the next model request will show compressed with"
                        + " message counts, not_long_enough or failed.")
    public ToolResultBlock compactContext() {
        return ToolResultBlock.success(PENDING);
    }

    private static boolean pending(ContentBlock block) {
        return block instanceof ToolResultBlock result
                && NAME.equals(result.getName())
                && result.completedState() == ToolResultState.SUCCESS
                && result.getOutput().size() == 1
                && result.getOutput().get(0) instanceof TextBlock text
                && PENDING.equals(text.getText());
    }

    // Only the trailing batch is actionable. Never re-run a request from an older turn.
    static boolean requested(List<Msg> messages) {
        for (int i = messages.size() - 1;
                i >= 0 && messages.get(i).getRole() == MsgRole.TOOL;
                i--) {
            if (messages.get(i).getContent().stream().anyMatch(CompactContextTool::pending))
                return true;
        }
        return false;
    }

    // A custom strategy may replace the prefix, but must retain the complete active exchange.
    static boolean preservesBatch(List<Msg> original, List<Msg> proposed) {
        int start = original.size() - 1;
        while (start > 0 && original.get(start).getRole() == MsgRole.TOOL) start--;
        int length = original.size() - start;
        return proposed.size() >= length
                && proposed.subList(proposed.size() - length, proposed.size())
                        .equals(original.subList(start, original.size()));
    }

    static List<Msg> compressed(List<Msg> messages, int before) {
        return finish(
                messages,
                "compressed before_messages=" + before + " after_messages=" + messages.size());
    }

    static List<Msg> finish(List<Msg> messages, String status) {
        List<Msg> updated = new ArrayList<>(messages);
        for (int i = messages.size() - 1;
                i >= 0 && messages.get(i).getRole() == MsgRole.TOOL;
                i--) {
            Msg message = messages.get(i);
            List<ContentBlock> blocks = new ArrayList<>(message.getContent());
            for (int j = 0; j < blocks.size(); j++) {
                if (!pending(blocks.get(j))) continue;
                ToolResultBlock result = (ToolResultBlock) blocks.get(j);
                blocks.set(
                        j,
                        ToolResultBlock.builder()
                                .id(result.getId())
                                .name(NAME)
                                .metadata(result.getMetadata())
                                .state(result.getState())
                                .executionDetails(result.getExecutionDetails())
                                .output(TextBlock.builder().text(status).build())
                                .build());
            }
            updated.set(i, message.withContent(blocks));
        }
        return updated;
    }
}
