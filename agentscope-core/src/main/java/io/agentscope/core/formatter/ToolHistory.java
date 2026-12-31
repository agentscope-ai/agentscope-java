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
package io.agentscope.core.formatter;

import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultMessage;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Request-only projection. A client call owns only its immediately following result batch. */
final class ToolHistory {
    private ToolHistory() {}

    static List<Msg> normalize(List<Msg> messages) {
        if (messages == null || messages.size() < 2) return messages;
        Map<String, ToolUseBlock> pending = new LinkedHashMap<>();
        List<Msg> projected = new ArrayList<>(messages.size());
        boolean changed = false;
        boolean seenClientCall = false;
        boolean collectingCalls = false;
        for (Msg msg : messages) {
            if (msg.getRole() == MsgRole.TOOL) {
                collectingCalls = false;
                // Standalone result fragments are also accepted by the formatter API.
                if (!seenClientCall || !msg.hasContentBlocks(ToolResultBlock.class)) {
                    projected.add(msg);
                    continue;
                }
                List<ContentBlock> kept = new ArrayList<>();
                for (ContentBlock block : msg.getContent()) {
                    if (block instanceof ToolResultBlock result
                            && !result.isServerTool()
                            && pending.remove(result.getId()) == null) {
                        changed = true;
                        continue;
                    }
                    kept.add(block);
                }
                if (kept.size() == msg.getContent().size()) projected.add(msg);
                else if (!kept.isEmpty()) projected.add(msg.withContent(kept));
                continue;
            }
            boolean callMessage =
                    msg.getRole() == MsgRole.ASSISTANT && msg.hasContentBlocks(ToolUseBlock.class);
            // Some providers split parallel calls across consecutive assistant messages.
            if (!pending.isEmpty() && !(collectingCalls && callMessage)) {
                projected.add(interrupted(pending));
                pending.clear();
                changed = true;
            }

            collectingCalls = callMessage;
            projected.add(msg);
            if (callMessage) {
                for (ContentBlock block : msg.getContent()) {
                    if (block instanceof ToolUseBlock call
                            && !call.isServerTool()
                            && call.getId() != null
                            && !call.getId().isBlank()) {
                        pending.put(call.getId(), call);
                        seenClientCall = true;
                    }
                }
            }
        }
        // A trailing partial call is still being assembled. Only close it at a turn boundary.
        return changed ? projected : messages;
    }

    private static Msg interrupted(Map<String, ToolUseBlock> pending) {
        List<ToolResultBlock> results = new ArrayList<>();
        for (var call : pending.values()) {
            results.add(
                    ToolResultBlock.builder()
                            .id(call.getId())
                            .name(call.getName())
                            .state(ToolResultState.INTERRUPTED)
                            .output(
                                    TextBlock.builder()
                                            .text(
                                                    "Tool execution interrupted before a result was"
                                                            + " recorded.")
                                            .build())
                            .build());
        }
        return new ToolResultMessage(results);
    }
}
