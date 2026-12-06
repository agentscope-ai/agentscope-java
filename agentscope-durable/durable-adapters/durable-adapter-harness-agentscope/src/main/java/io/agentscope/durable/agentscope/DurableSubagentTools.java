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
package io.agentscope.durable.agentscope;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.agentscope.durable.DelegatedJobExecutor;
import io.agentscope.durable.DelegationExecutor;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableMessages.Input;
import io.agentscope.durable.DurableTypes.DelegationPolicy;
import io.agentscope.durable.DurableTypes.DelegationTarget;
import io.agentscope.durable.DurableTypes.ThreadBinding;
import io.agentscope.durable.DurableTypes.ThreadSpec;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.ToolBinding;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/** An allowlist of registered, version-pinned child Harnesses and its matching Job tools. */
public final class DurableSubagentTools {
    public record Child(
            String name,
            String description,
            ThreadBinding binding,
            boolean inheritPermissions,
            boolean includeParentContext,
            @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean wakeOnCompletion) {
        public Child(String name, String description, ThreadBinding binding) {
            this(name, description, binding, true, false);
        }

        public Child(
                String name,
                String description,
                ThreadBinding binding,
                boolean inheritPermissions,
                boolean includeParentContext) {
            this(name, description, binding, inheritPermissions, includeParentContext, false);
        }

        public Child {
            DurableJson.text(name, "subagent name");
            Objects.requireNonNull(description, "description");
            Objects.requireNonNull(binding, "binding");
        }

        /** Uses the declaration's model-facing identity and a separately registered child Harness. */
        public static Child from(SubagentDeclaration declaration, ThreadBinding binding) {
            if (declaration.isRemote())
                throw new IllegalArgumentException(
                        "Register a Durable child Harness for this declaration");
            return new Child(
                    declaration.getName(),
                    declaration.getDescription(),
                    binding,
                    declaration.isInheritParentPermissions(),
                    false);
        }
    }

    record Context(List<String> history, DelegationPolicy policy) {}

    private static final Map<String, String> TEXT = Map.of("type", "string");
    private static final Map<String, String> INTEGER = Map.of("type", "integer");

    private final List<ToolBinding> bindings;
    private final DelegatedJobExecutor executor;

    public DurableSubagentTools(
            SessionBackend backend,
            String route,
            boolean allowCompletionWakeups,
            Collection<Child> declarations) {
        var children = new TreeMap<String, Child>();
        for (var child : declarations) {
            if (children.putIfAbsent(child.name(), child) != null)
                throw new IllegalArgumentException("Duplicate subagent: " + child.name());
        }
        if (children.isEmpty())
            throw new IllegalArgumentException("At least one subagent is required");
        var agentList =
                children.values().stream()
                        .map(child -> child.name() + " — " + child.description())
                        .toList();
        var start =
                tool(
                        route,
                        DelegatedJobExecutor.START,
                        "Start a child on its own Thread. Returns a receipt immediately. Available"
                                + " children: "
                                + String.join("; ", agentList),
                        Map.of(
                                "agent",
                                Map.of("type", "string", "enum", List.copyOf(children.keySet())),
                                "task",
                                TEXT,
                                "wake_on_completion",
                                Map.of(
                                        "type",
                                        "boolean",
                                        "description",
                                        "Request a new parent Turn if idle when this job"
                                                + " finishes")),
                        List.of("agent", "task"),
                        Map.of("children", children));
        bindings =
                List.of(
                        start,
                        tool(
                                route,
                                DelegatedJobExecutor.GET,
                                "Read Job status and result. Omit turnId to read the latest"
                                        + " admitted Turn.",
                                Map.of("jobId", TEXT, "turnId", TEXT),
                                List.of("jobId"),
                                Map.of()),
                        tool(
                                route,
                                DelegatedJobExecutor.LIST,
                                "List Job summaries in this Thread. Follow the cursor even if a"
                                        + " filtered page is empty.",
                                Map.of(
                                        "status",
                                        Map.of(
                                                "type",
                                                "string",
                                                "enum",
                                                Arrays.stream(TurnStatus.values())
                                                        .map(Enum::name)
                                                        .toList()),
                                        "cursor",
                                        TEXT,
                                        "limit",
                                        INTEGER),
                                List.of(),
                                Map.of()),
                        tool(
                                route,
                                DelegatedJobExecutor.CANCEL,
                                "Request cancellation of a Job Turn. Omit turnId to target the"
                                        + " current Job Turn.",
                                Map.of("jobId", TEXT, "turnId", TEXT),
                                List.of("jobId"),
                                Map.of()),
                        tool(
                                route,
                                DelegatedJobExecutor.UPDATE,
                                "STEER the active Job Turn, or INTERRUPT it and queue a"
                                    + " replacement. Both require turnId. ENQUEUE adds a follow-up"
                                    + " without turnId.",
                                Map.of(
                                        "jobId",
                                        TEXT,
                                        "turnId",
                                        TEXT,
                                        "message",
                                        TEXT,
                                        "mode",
                                        Map.of(
                                                "type",
                                                "string",
                                                "enum",
                                                List.of("STEER", "ENQUEUE", "INTERRUPT"))),
                                List.of("jobId", "mode", "message"),
                                Map.of()),
                        tool(
                                route,
                                DelegatedJobExecutor.AWAIT,
                                "Wait for the Job's latest Turn. Use only when the current work"
                                        + " depends on its result.",
                                Map.of("jobId", TEXT, "timeoutMillis", INTEGER),
                                List.of("jobId", "timeoutMillis"),
                                Map.of()));
        executor =
                new DelegatedJobExecutor(
                        backend,
                        request -> {
                            start.verify(request);
                            var arguments = request.call().arguments();
                            var child = children.get(arguments.path("agent").asText(""));
                            if (child == null)
                                throw new DurableException(
                                        DurableException.Code.NOT_FOUND, "Unknown subagent");
                            var task = arguments.path("task");
                            if (!task.isTextual() || task.textValue().isBlank())
                                throw new DurableException(
                                        DurableException.Code.INVALID,
                                        "task must be non-blank text");
                            var frozen =
                                    request.call().delegationContext() == null
                                            ? new Context(List.of(), null)
                                            : DurableJson.convert(
                                                    request.call().delegationContext(),
                                                    Context.class);
                            String input =
                                    frozen.history().isEmpty()
                                            ? task.textValue()
                                            : "Parent conversation excerpt:\n"
                                                    + String.join("\n", frozen.history())
                                                    + "\n\nDelegated task:\n"
                                                    + task.textValue();
                            return new DelegationTarget(
                                    new ThreadSpec(
                                            DelegationExecutor.childThread(request),
                                            child.binding()),
                                    DurableJson.value(Input.text(input)),
                                    true,
                                    child.wakeOnCompletion(),
                                    frozen.policy());
                        },
                        allowCompletionWakeups);
    }

    public List<ToolBinding> bindings() {
        return bindings;
    }

    public DelegatedJobExecutor executor() {
        return executor;
    }

    private static ToolBinding tool(
            String route,
            String name,
            String description,
            Map<String, ?> properties,
            List<String> required,
            Map<String, ?> target) {
        return new ToolBinding(
                name,
                "1",
                route,
                DurableJson.value(
                        Map.of(
                                "name",
                                name,
                                "description",
                                description,
                                "parameters",
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        properties,
                                        "required",
                                        required,
                                        "additionalProperties",
                                        false))),
                DurableJson.value(target));
    }
}
