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
package io.agentscope.core.middleware;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.state.Task;
import io.agentscope.core.state.TaskContextState;
import io.agentscope.core.state.TaskRequirement;
import io.agentscope.core.tool.builtin.TodoTools;
import io.agentscope.core.util.JsonException;
import io.agentscope.core.util.JsonUtils;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Pure, transient projection. Never appends reminders to durable conversation history. */
public final class TaskContextProjection {
    private TaskContextProjection() {}

    private static boolean tracked(ToolResultBlock result) {
        return "todo_write".equals(result.getName())
                && "tasksContext".equals(result.getMetadata().get("context.state_key"));
    }

    private static boolean hasVisibleTodoState(List<Msg> input, long revision, List<Task> tasks) {
        Map<String, ToolUseBlock> pendingCalls = new HashMap<>();
        for (Msg message : input) {
            for (var block : message.getContent()) {
                if (message.getRole() == MsgRole.ASSISTANT
                        && block instanceof ToolUseBlock use
                        && "todo_write".equals(use.getName())
                        && use.getId() != null) {
                    pendingCalls.put(use.getId(), use);
                } else if (message.getRole() == MsgRole.TOOL
                        && block instanceof ToolResultBlock result
                        && tracked(result)
                        && current(result, revision, tasks, pendingCalls.remove(result.getId()))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean current(
            ToolResultBlock result, long revision, List<Task> tasks, ToolUseBlock call) {
        if (result.getState() == ToolResultState.ERROR
                || !(result.getMetadata().get("context.state_revision")
                        instanceof Number resultRevision)
                || resultRevision.longValue() != revision) {
            return false;
        }
        Object representation = result.getMetadata().get("context.representation");
        if ("receipt".equals(representation)) {
            // The text is for the model only. Visibility rests on the digest of the arguments the
            // receipt was issued for, which the paired call must still hash to.
            return result.getMetadata().get("context.args_digest") instanceof String digest
                    && intactTodoCall(call, digest);
        }
        // Legacy "full" receipts carry no digest, so their rendered text is still what is compared.
        return "full".equals(representation)
                && result.getOutput().size() == 1
                && result.getOutput().get(0) instanceof TextBlock text
                && TodoTools.render(tasks).equals(text.getText());
    }

    /**
     * True while the paired call still hashes to the digest recorded on its receipt. The parsed
     * input is required, because Anthropic and Ollama replay only it. Raw JSON, when present, has
     * to match as well, because Gemini, OpenAI and DashScope prefer it.
     */
    private static boolean intactTodoCall(ToolUseBlock call, String digest) {
        if (call == null
                || call.hasMalformedArguments()
                || !digest.equals(TodoTools.argsDigest(suppliedTodos(call.getInput())))) {
            return false;
        }
        String content = call.getContent();
        if (content == null || content.isEmpty()) {
            return true;
        }
        try {
            Map<?, ?> args = JsonUtils.getJsonCodec().fromJson(content, Map.class);
            return args != null && digest.equals(TodoTools.argsDigest(suppliedTodos(args)));
        } catch (JsonException e) {
            return false;
        }
    }

    /**
     * The todos a call supplied, or {@code null} when it supplied none here. An explicit null clears
     * the list, as {@code TodoTools.write} treats it.
     */
    private static Object suppliedTodos(Map<?, ?> args) {
        if (args == null || !args.containsKey("todos")) {
            return null;
        }
        Object todos = args.get("todos");
        return todos == null ? List.of() : todos;
    }

    public static List<Msg> project(List<Msg> input, TaskContextState state) {
        return project(input, state, true);
    }

    /** Requirement/evidence projections require an explicitly enabled capability. */
    public static List<Msg> project(List<Msg> input, TaskContextState state, boolean assurance) {
        return project(input, state, assurance, assurance);
    }

    /** Selects requirement and verification projections independently. */
    public static List<Msg> project(
            List<Msg> input,
            TaskContextState state,
            boolean requirements,
            boolean verificationResults) {
        state = state.snapshot();
        List<Task> tasks = state.getTasks();
        long revision = state.getRevision();
        List<Msg> messages = new ArrayList<>();
        for (Msg message : input) {
            if (message.getMetadata() != null
                    && Boolean.TRUE.equals(message.getMetadata().get(Msg.METADATA_SYNTHETIC))
                    && "todo_state".equals(message.getMetadata().get(Msg.METADATA_REMINDER_KIND))) {
                continue;
            }
            messages.add(message);
        }
        boolean visible = hasVisibleTodoState(messages, revision, tasks);
        if ((!visible && (!tasks.isEmpty() || revision > 0))
                || (requirements && !state.getRequirements().isEmpty())
                || ((requirements || verificationResults) && state.getScope() != null)
                || (verificationResults && !state.getVerifications().isEmpty())) {
            messages.add(
                    Msg.builder()
                            .id("harness:todo_state")
                            .role(MsgRole.USER)
                            .name("system")
                            .textContent(
                                    "<TASK_STATE revision=\""
                                            + revision
                                            + "\">\n"
                                            + ((requirements || verificationResults)
                                                    ? renderScope(state.getScope())
                                                    : "")
                                            + (visible
                                                    ? "Todo progress: use the latest todo_write"
                                                            + " call and receipt.\n"
                                                    : "Current todo status (agent-maintained, not"
                                                            + " independent verification):\n"
                                                            + escape(TodoTools.render(tasks)))
                                            + (requirements
                                                    ? renderRequirements(state.getRequirements())
                                                    : "")
                                            + (verificationResults
                                                    ? renderVerifications(state)
                                                    : "")
                                            + "\n</TASK_STATE>")
                            .metadata(
                                    Map.of(
                                            Msg.METADATA_SYNTHETIC,
                                            true,
                                            Msg.METADATA_REMINDER_KIND,
                                            "todo_state"))
                            .build());
        }
        return List.copyOf(messages);
    }

    private static String renderRequirements(List<TaskRequirement> requirements) {
        if (requirements.isEmpty()) return "";
        StringBuilder text =
                new StringBuilder(
                        "\n"
                                + "<REQUIREMENTS>\n"
                                + "CANDIDATE = unconfirmed proposal; CONFIRMED = authorized"
                                + " requirement, not verified satisfaction; REJECTED = inactive."
                                + " Proposed source references are unverified.\n");
        for (var requirement : requirements) {
            text.append(escape(requirement.id()))
                    .append(" | ")
                    .append(requirement.kind())
                    .append(" | ")
                    .append(requirement.status())
                    .append(" | ")
                    .append(escape(requirement.text()))
                    .append("\nProposed source: ")
                    .append(escape(requirement.proposedSourceRef()));
            if (requirement.decision() != null) {
                text.append("\nDecision: ")
                        .append(requirement.decision().authority())
                        .append(" | ")
                        .append(escape(requirement.decision().sourceRef()));
            }
            text.append('\n');
        }
        return text.append("</REQUIREMENTS>").toString();
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String renderVerifications(TaskContextState state) {
        if (state.getVerifications().isEmpty()) return "";
        StringBuilder text =
                new StringBuilder(
                        "\n"
                            + "<VERIFICATION>\n"
                            + "These are bounded checks, not an overall task completion verdict."
                            + " STALE evidence must not be used for current acceptance.\n");
        for (var report : state.getVerifications()) {
            boolean current = report.binding().equals(state.getEvidenceBinding());
            text.append(escape(report.requirementId()))
                    .append(" | ")
                    .append(current ? report.outcome().name() : "STALE")
                    .append(" | verifier=")
                    .append(escape(report.verifierId()))
                    .append(" | evidence=verification_")
                    .append(escape(report.id()))
                    .append(" | action=")
                    .append(escape(report.actionId()))
                    .append("\nChecked version: ")
                    .append(escape(report.binding().subjectVersion()))
                    .append("\nReason: ")
                    .append(escape(report.reason()))
                    .append('\n');
        }
        return text.append("</VERIFICATION>").toString();
    }

    private static String renderScope(TaskContextState.Scope scope) {
        if (scope == null) return "";
        return "Task: "
                + escape(scope.taskId())
                + "\nObjective: "
                + escape(scope.objective())
                + "\nObjective source: "
                + escape(scope.sourceRef())
                + "\n";
    }
}
