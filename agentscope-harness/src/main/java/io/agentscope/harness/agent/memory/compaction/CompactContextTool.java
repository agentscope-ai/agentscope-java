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
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.Tool;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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
                        + " Keep the original context while investigating or when exact earlier"
                        + " details are still needed. After this tool batch, the next model request"
                        + " will show compressed with message counts, not_long_enough or failed.")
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

    // InboxMiddleware.notification uses its own provenance fields, not Msg.METADATA_SYNTHETIC.
    private static boolean inboxNotification(Msg message) {
        var metadata = message.getMetadata();
        return message.getRole() == MsgRole.USER
                && Boolean.TRUE.equals(metadata.get("synthetic"))
                && "background_event".equals(metadata.get("reminderKind"))
                && metadata.get("source") instanceof String
                && metadata.get("hintId") instanceof String id
                && !id.isBlank();
    }

    /** Identify the latest complete exchange once, before projections or offload change the view. */
    public static Batch currentBatch(List<Msg> history, boolean canCommit) {
        int end = history.size();
        while (end > 0 && inboxNotification(history.get(end - 1))) end--;
        int start = end;
        while (start > 0 && history.get(start - 1).getRole() == MsgRole.TOOL) start--;
        if (start == 0 || start == end) return Batch.NONE;
        Msg assistant = history.get(start - 1);
        if (assistant.getRole() != MsgRole.ASSISTANT || assistant.getId() == null)
            return Batch.NONE;
        Map<String, String> outstanding = new HashMap<>();
        for (var call : assistant.getContentBlocks(ToolUseBlock.class)) {
            if (call.isServerTool()) continue;
            if (call.getId() == null || outstanding.put(call.getId(), call.getName()) != null)
                return Batch.NONE;
        }
        Map<String, String> receipts = new HashMap<>();
        for (int i = start; i < end; i++) {
            Msg message = history.get(i);
            if (message.getId() == null) return Batch.NONE;
            for (var result : message.getContentBlocks(ToolResultBlock.class)) {
                if (result.isServerTool()) continue;
                String name = outstanding.remove(result.getId());
                if (name == null || result.isSuspended()) return Batch.NONE;
                if (NAME.equals(name) && pending(result))
                    receipts.put(result.getId(), message.getId());
            }
        }
        return outstanding.isEmpty() && !receipts.isEmpty()
                ? new Batch(assistant.getId(), Map.copyOf(receipts), canCommit)
                : Batch.NONE;
    }

    /** Canonical message and call IDs bind a receipt to this batch even when a call ID is reused. */
    public static final class Batch {
        public static final Batch NONE = new Batch(null, Map.of(), false);
        private final String assistantId;
        private final Map<String, String> receipts;
        final boolean proactive;

        private Batch(String assistantId, Map<String, String> receipts, boolean proactive) {
            this.assistantId = assistantId;
            this.receipts = receipts;
            this.proactive = proactive;
        }

        // Keep the assistant, all results and any trailing notifications together.
        int start(List<Msg> messages) {
            for (int i = messages.size() - 1; i >= 0; i--) {
                Msg message = messages.get(i);
                if (message.getRole() == MsgRole.ASSISTANT && assistantId.equals(message.getId()))
                    return i;
            }
            return messages.size();
        }

        boolean preservesBatch(List<Msg> original, List<Msg> proposed) {
            int start = start(original);
            int length = original.size() - start;
            return proposed.size() >= length
                    && proposed.subList(proposed.size() - length, proposed.size())
                            .equals(original.subList(start, original.size()));
        }

        List<Msg> compressed(List<Msg> messages, int before) {
            return finish(
                    messages,
                    "compressed before_messages=" + before + " after_messages=" + messages.size());
        }

        /** Request middleware may regroup results into new TOOL messages. Rebind only within
         * the canonical assistant's contiguous result batch, before any subsequent user input. */
        public List<Msg> failProjectedIfUncommittable(List<Msg> messages) {
            if (this == NONE || proactive) return messages;
            int assistant = start(messages);
            if (assistant == messages.size()) return messages;
            int end = assistant + 1;
            while (end < messages.size() && messages.get(end).getRole() == MsgRole.TOOL) end++;
            Batch projected = currentBatch(messages.subList(assistant, end), false);
            if (projected == NONE) return messages;
            return projected.finish(messages, "failed", receipts.keySet());
        }

        /** Persist only the canonical receipts, never the request projection. */
        public List<Msg> failIfUncommittable(List<Msg> messages) {
            return this == NONE || proactive ? messages : finish(messages, "failed");
        }

        List<Msg> finish(List<Msg> messages, String status) {
            return finish(messages, status, receipts.keySet());
        }

        private List<Msg> finish(
                List<Msg> messages, String status, java.util.Set<String> canonicalCalls) {
            List<Msg> updated = new ArrayList<>(messages);
            for (int i = start(messages) + 1; i < messages.size(); i++) {
                Msg message = messages.get(i);
                if (message.getRole() != MsgRole.TOOL) break;
                if (!receipts.containsValue(message.getId())) continue;
                List<ContentBlock> blocks = new ArrayList<>(message.getContent());
                for (int j = 0; j < blocks.size(); j++) {
                    if (!pending(blocks.get(j))) continue;
                    ToolResultBlock result = (ToolResultBlock) blocks.get(j);
                    if (result.getId() == null
                            || !canonicalCalls.contains(result.getId())
                            || !message.getId().equals(receipts.get(result.getId()))) continue;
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
}
