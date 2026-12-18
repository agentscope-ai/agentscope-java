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
package io.agentscope.core.tool.builtin;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.Task;
import io.agentscope.core.state.TaskContextState;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Built-in task-list tool that lets the agent maintain a structured todo list for the current
 * session, mirroring opencode's {@code todowrite}.
 *
 * <p>The single {@code todo_write} tool uses <b>full-list-replace</b> semantics: the model passes
 * the <i>entire</i> updated list every call and the tool rebuilds
 * {@link AgentState#getTasksContext()} from it. This is intentionally simpler than a granular
 * create/update/delete surface — the model never has to reason about ids or partial diffs, and the
 * latest complete list is always the source of truth (and is re-surfaced every turn by
 * {@code TaskReminderMiddleware}).
 *
 * <p>The list is persisted automatically: {@code AgentState.tasksContext} is part of the agent
 * state that {@code ReActAgent} flushes to its {@code AgentStateStore} after every call.
 *
 * <p>This tool is independent from the harness {@code TaskTool} ({@code task_output} /
 * {@code task_cancel} / {@code task_list}), which manages background <i>subagent</i> runs — a
 * different layer that this tool neither reads nor writes.
 */
public class TodoTools {

    private static final String DESCRIPTION =
            """
            Create and maintain a structured task list for the current session. Tracks progress,
            organizes multi-step work, and surfaces status to the user. Pass the COMPLETE updated
            list every call — this tool replaces the whole list (it does not merge).

            ## When to use
            Use proactively when:
            - The task needs 3+ distinct steps or actions
            - The work is non-trivial and benefits from planning
            - The user gives multiple tasks (numbered or comma-separated) or asks for a todo list
            - New instructions arrive — capture them as todos
            - You start a task — mark it in_progress (only one at a time) before working
            - You finish a task — mark it completed and add any follow-ups you discovered

            ## When NOT to use
            Skip when the work is a single straightforward step (<3 trivial steps), or the request
            is purely informational/conversational, or tracking adds no value.

            ## States
            - pending     — not started
            - in_progress — actively working (exactly ONE at a time)
            - completed   — finished successfully

            ## Rules
            - Update status in real time; do not batch completions.
            - Mark completed only after the work is actually done, including any required
              verification — never based on intent.
            - Keep exactly one task in_progress while work remains.
            - If blocked or partial, keep the task in_progress and add a follow-up todo describing
              the blocker.
            - Items must be specific and actionable; break large work into smaller steps.
            - To drop a task that is no longer needed, simply omit it from the list.
            """;

    /**
     * Replaces the session task list with {@code todos}.
     *
     * <p>{@code state} is auto-injected by the framework ({@code stateInjected = true}) and is not
     * part of the model-visible schema.
     */
    @Tool(
            name = "todo_write",
            description = DESCRIPTION,
            stateInjected = true,
            readOnly = false,
            concurrencySafe = false)
    public ToolResultBlock write(
            @ToolParam(
                            name = "todos",
                            description =
                                    "The COMPLETE updated todo list. Replaces the existing list"
                                            + " entirely.")
                    List<TodoItem> todos,
            AgentState state) {
        return writeTodos(todos, state, false);
    }

    /** Compatibility entry point that renders the full structured checklist. */
    public String todoWrite(List<TodoItem> todos, AgentState state) {
        return ((TextBlock) writeTodos(todos, state, true).getOutput().get(0)).getText();
    }

    private ToolResultBlock writeTodos(List<TodoItem> todos, AgentState state, boolean checklist) {
        if (state == null) {
            return ToolResultBlock.error("agent state unavailable; cannot persist todo list.");
        }
        NormalizedTodos normalized = normalizeTodos(todos == null ? List.of() : todos);
        if (normalized.error() != null) {
            return ToolResultBlock.error(normalized.error());
        }
        List<NormalizedTodo> items = normalized.items();

        TaskContextState ctx = state.getTasksContext();
        TaskContextState snapshot = ctx.snapshot();
        // Preserve ids/created_at/metadata for tasks whose content matches an existing one
        // (FIFO per subject so duplicate subjects never collide on the same ID).
        Map<String, Deque<Task>> byContent = new LinkedHashMap<>();
        for (Task existing : snapshot.getTasks()) {
            byContent
                    .computeIfAbsent(existing.getSubject(), k -> new ArrayDeque<>())
                    .addLast(existing);
        }

        List<Task> rebuilt = new ArrayList<>(items.size());
        Set<String> survivingIds = new LinkedHashSet<>();
        Set<String> completedIds = new LinkedHashSet<>();
        for (NormalizedTodo item : items) {
            Deque<Task> queue = byContent.get(item.content());
            Task prior = queue == null ? null : queue.pollFirst();
            Map<String, Object> metadata = new LinkedHashMap<>();
            if (prior != null && prior.getMetadata() != null) {
                metadata.putAll(prior.getMetadata());
            }
            if (item.priority() != null) {
                metadata.put("priority", item.priority());
            }
            Task.Builder b =
                    Task.builder()
                            .subject(item.content())
                            .description(
                                    prior != null && prior.getDescription() != null
                                            ? prior.getDescription()
                                            : item.content())
                            .state(item.state())
                            .metadata(metadata.isEmpty() ? null : metadata);
            if (prior != null) {
                b.id(prior.getId())
                        .createdAt(prior.getCreatedAt())
                        .owner(prior.getOwner())
                        .blocks(prior.getBlocks())
                        .blockedBy(prior.getBlockedBy());
            }
            Task task = b.build();
            survivingIds.add(task.getId());
            if (task.getState() == Task.State.COMPLETED) {
                completedIds.add(task.getId());
            }
            rebuilt.add(task);
        }

        // Prune dependency references to removed tasks, auto-unblock tasks whose blockers
        // completed, and restore blockedBy when a completed blocker is reopened.
        Map<String, List<String>> activeBlockersByTarget = new LinkedHashMap<>();
        for (Task t : rebuilt) {
            if (t.getState() == Task.State.COMPLETED || t.getBlocks().isEmpty()) {
                continue;
            }
            for (String blockedId : t.getBlocks()) {
                if (survivingIds.contains(blockedId)) {
                    activeBlockersByTarget
                            .computeIfAbsent(blockedId, k -> new ArrayList<>())
                            .add(t.getId());
                }
            }
        }

        for (int i = 0; i < rebuilt.size(); i++) {
            Task t = rebuilt.get(i);
            List<String> activeBlockers = activeBlockersByTarget.getOrDefault(t.getId(), List.of());
            if (t.getBlocks().isEmpty() && t.getBlockedBy().isEmpty() && activeBlockers.isEmpty()) {
                continue;
            }
            List<String> filteredBlocks =
                    t.getBlocks().stream().filter(survivingIds::contains).toList();
            List<String> filteredBlockedBy = new ArrayList<>();
            for (String id : t.getBlockedBy()) {
                if (survivingIds.contains(id)
                        && !completedIds.contains(id)
                        && !filteredBlockedBy.contains(id)) {
                    filteredBlockedBy.add(id);
                }
            }
            for (String blockerId : activeBlockers) {
                if (!filteredBlockedBy.contains(blockerId)) {
                    filteredBlockedBy.add(blockerId);
                }
            }
            if (!filteredBlocks.equals(t.getBlocks())
                    || !filteredBlockedBy.equals(t.getBlockedBy())) {
                rebuilt.set(
                        i,
                        Task.builder()
                                .id(t.getId())
                                .createdAt(t.getCreatedAt())
                                .subject(t.getSubject())
                                .description(t.getDescription())
                                .state(t.getState())
                                .owner(t.getOwner())
                                .metadata(t.getMetadata().isEmpty() ? null : t.getMetadata())
                                .blocks(filteredBlocks)
                                .blockedBy(filteredBlockedBy)
                                .build());
            }
        }

        ctx.replaceTasks(rebuilt, snapshot.getRevision());
        long revision = ctx.getRevision();
        String text = checklist ? render(rebuilt) : receipt(revision, rebuilt);
        return ToolResultBlock.of(
                        TextBlock.builder().text(text).build(),
                        Map.of(
                                "context.state_key",
                                "tasksContext",
                                "context.state_revision",
                                revision,
                                "context.representation",
                                checklist ? "full" : "receipt",
                                "context.args_digest",
                                digest(items)))
                .withState(ToolResultState.SUCCESS);
    }

    /**
     * Digest of the todo arguments a write accepted, or {@code null} for any other shape. Only the
     * supplied fields take part, so nothing carried over from an earlier revision can make a
     * replayed call look different from the one its receipt was issued for.
     */
    public static String argsDigest(Object todos) {
        if (!(todos instanceof List<?> items)) {
            return null;
        }
        NormalizedTodos normalized = normalizeTodos(items);
        return normalized.error() != null ? null : digest(normalized.items());
    }

    private static String digest(List<NormalizedTodo> items) {
        StringBuilder canonical = new StringBuilder();
        for (NormalizedTodo item : items) {
            appendField(canonical, item.state().name());
            appendField(canonical, item.content());
            appendField(canonical, item.priority());
        }
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /** Validates and normalizes candidate todo items once for both persistence and digests. */
    private static NormalizedTodos normalizeTodos(List<?> items) {
        // Validate the single-in_progress invariant before mutating anything (reject, don't
        // downgrade): the model is responsible for keeping exactly one active task.
        int inProgress = 0;
        List<NormalizedTodo> normalized = new ArrayList<>(items.size());
        for (Object item : items) {
            if (item == null) {
                return NormalizedTodos.invalid("todos must not contain null items.");
            }
            Object contentObj;
            Object statusObj;
            Object priorityObj;
            if (item instanceof Map<?, ?> args) {
                contentObj = args.get("content");
                statusObj = args.get("status");
                priorityObj = args.get("priority");
            } else if (item instanceof TodoItem todo) {
                contentObj = todo.getContent();
                statusObj = todo.getStatus();
                priorityObj = todo.getPriority();
            } else {
                return NormalizedTodos.invalid("todos items must be TodoItem or Map.");
            }
            if (!(contentObj == null || contentObj instanceof String)
                    || !(statusObj == null || statusObj instanceof String)
                    || !(priorityObj == null || priorityObj instanceof String)) {
                return NormalizedTodos.invalid("todo fields must be strings.");
            }
            String content = (String) contentObj;
            String status = (String) statusObj;
            String priority = (String) priorityObj;
            Task.State parsed = parseState(status);
            if (parsed == null) {
                return NormalizedTodos.invalid(
                        "invalid status '"
                                + status
                                + "' for todo '"
                                + safe(content)
                                + "'. Allowed: pending, in_progress, completed.");
            }
            if (parsed == Task.State.IN_PROGRESS) {
                inProgress++;
            }
            if (content == null || content.isBlank()) {
                return NormalizedTodos.invalid("every todo must have non-blank content.");
            }
            normalized.add(new NormalizedTodo(content, parsed, normalizePriority(priority)));
        }
        if (inProgress > 1) {
            return NormalizedTodos.invalid(
                    "at most one task may be in_progress at a time, but "
                            + inProgress
                            + " were provided. Keep exactly one in_progress.");
        }
        return NormalizedTodos.ok(normalized);
    }

    private record NormalizedTodo(String content, Task.State state, String priority) {}

    private record NormalizedTodos(List<NormalizedTodo> items, String error) {
        static NormalizedTodos ok(List<NormalizedTodo> items) {
            return new NormalizedTodos(items, null);
        }

        static NormalizedTodos invalid(String error) {
            return new NormalizedTodos(null, error);
        }
    }

    /** Appends {@code value} length-prefixed, or {@code -} for null, so no value can forge a field. */
    private static void appendField(StringBuilder canonical, String value) {
        if (value == null) {
            canonical.append('-');
        } else {
            canonical.append(value.length()).append(':').append(value);
        }
    }

    /** Formats the immutable tool receipt for a given task revision and list. */
    public static String receipt(long revision, List<Task> tasks) {
        if (tasks == null || tasks.isEmpty()) {
            return "Todo list cleared (revision " + revision + ").";
        }
        long open = tasks.stream().filter(t -> t.getState() != Task.State.COMPLETED).count();
        return "Todo list updated (revision " + revision + "; " + open + " open).";
    }

    public static String render(List<Task> tasks) {
        if (tasks.isEmpty()) {
            return "Todo list cleared (0 items).";
        }
        long open = tasks.stream().filter(t -> t.getState() != Task.State.COMPLETED).count();
        StringBuilder sb = new StringBuilder();
        sb.append(open).append(" open todo(s):\n");
        for (Task t : tasks) {
            sb.append(marker(t.getState())).append(' ').append(t.getSubject());
            Object priority = t.getMetadata() == null ? null : t.getMetadata().get("priority");
            if (priority != null) {
                sb.append(" (priority: ").append(priority).append(')');
            }
            sb.append('\n');
        }
        return sb.toString().stripTrailing();
    }

    static String marker(Task.State state) {
        return switch (state) {
            case COMPLETED -> "- [x]";
            case IN_PROGRESS -> "- [~]";
            case PENDING -> "- [ ]";
        };
    }

    private static Task.State parseState(String wire) {
        if (wire == null || wire.isBlank()) {
            return Task.State.PENDING;
        }
        try {
            return Task.State.fromWire(wire.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String normalizePriority(String priority) {
        if (priority == null || priority.isBlank()) {
            return null;
        }
        String p = priority.trim().toLowerCase();
        return switch (p) {
            case "high", "medium", "low" -> p;
            default -> null;
        };
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    /** A single todo item as supplied by the model. */
    public static final class TodoItem {
        private final String content;
        private final String status;
        private final String priority;

        @JsonCreator
        public TodoItem(
                @JsonProperty("content") String content,
                @JsonProperty("status") String status,
                @JsonProperty("priority") String priority) {
            this.content = content;
            this.status = status;
            this.priority = priority;
        }

        @JsonProperty("content")
        @JsonPropertyDescription("Brief, specific, actionable description of the task.")
        public String getContent() {
            return content;
        }

        @JsonProperty("status")
        @JsonPropertyDescription("One of: pending, in_progress, completed.")
        public String getStatus() {
            return status;
        }

        @JsonProperty("priority")
        @JsonPropertyDescription("Optional priority: high, medium, or low.")
        public String getPriority() {
            return priority;
        }
    }
}
