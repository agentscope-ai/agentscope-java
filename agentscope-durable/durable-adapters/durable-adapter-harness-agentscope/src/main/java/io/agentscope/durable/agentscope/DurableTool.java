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

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableMessages.Text;
import io.agentscope.durable.DurableMessages.ToolResponse;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.Signal;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.WaitCondition;
import io.agentscope.durable.HarnessContext;
import io.agentscope.durable.ThreadState;
import io.agentscope.durable.ToolBinding;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/** An Agent tool with recoverable stages. Only an admitted tool call may invoke a definition. */
public final class DurableTool {
    private final ToolSchema schema;
    private final Task task;
    private final Map<String, ToolBinding> operations;
    private final String binding;

    private DurableTool(ToolSchema schema, Task task, List<ToolBinding> operations) {
        this.operations = ToolBinding.catalog(operations);
        this.schema =
                DurableJson.convert(
                        DurableJson.value(Objects.requireNonNull(schema)), ToolSchema.class);
        this.task = Objects.requireNonNull(task);
        binding = DurableJson.hash(List.of(schema, task.name(), task.version(), this.operations));
    }

    public static DurableTool defineTool(ToolSchema schema, Task task, ToolBinding... operations) {
        return new DurableTool(schema, task, List.of(operations));
    }

    public static DurableTool defineTool(
            ToolSchema schema, String version, Function<Context, Decision> handler) {
        return defineTool(schema, defineTask(schema.getName(), version, handler));
    }

    ToolBinding operation(String name) {
        var binding = operations.get(name);
        if (binding == null)
            throw new IllegalArgumentException("Undeclared tool operation: " + name);
        return binding;
    }

    public static Task defineTask(
            String name, String version, Function<Context, Decision> handler) {
        return new Task(name, version, handler);
    }

    public record Task(String name, String version, Function<Context, Decision> handler) {
        public Task {
            DurableJson.text(name, "task name");
            DurableJson.text(version, "task version");
            Objects.requireNonNull(handler);
        }
    }

    public ToolSchema schema() {
        return DurableJson.convert(DurableJson.value(schema), ToolSchema.class);
    }

    String binding() {
        return binding;
    }

    Decision advance(Context context) {
        return Objects.requireNonNull(task.handler().apply(context));
    }

    public sealed interface Decision permits Continue, Await, Call, Complete {}

    public record Continue(String phase, JsonNode checkpoint) implements Decision {
        public Continue {
            DurableJson.text(phase, "next phase");
            checkpoint = DurableJson.copy(checkpoint);
        }
    }

    public record Await(String phase, JsonNode checkpoint, WaitCondition waiting)
            implements Decision {
        public Await {
            DurableJson.text(phase, "resume phase");
            checkpoint = DurableJson.copy(checkpoint);
            if (!waiting.key().startsWith("x.") || !waiting.targets().isEmpty())
                throw new IllegalArgumentException("Expected an application signal key");
        }
    }

    /** A declared executor operation, uniquely identified by slot within this tool call. */
    public record Call(
            String phase, JsonNode checkpoint, String slot, String operation, JsonNode arguments)
            implements Decision {
        public Call {
            DurableJson.text(phase, "resume phase");
            DurableJson.text(slot, "operation slot");
            DurableJson.text(operation, "operation name");
            checkpoint = DurableJson.copy(checkpoint);
            arguments = DurableJson.copy(arguments);
            if (!arguments.isObject())
                throw new IllegalArgumentException("Expected object arguments");
        }
    }

    public static Call call(
            String phase, Object checkpoint, String slot, String operation, Object arguments) {
        return new Call(
                phase,
                DurableJson.value(checkpoint),
                slot,
                operation,
                DurableJson.value(arguments));
    }

    public record Complete(ToolResponse result) implements Decision {
        public Complete {
            Objects.requireNonNull(result);
        }
    }

    public static Continue next(String phase, Object checkpoint) {
        return new Continue(phase, DurableJson.value(checkpoint));
    }

    public static Await await(String phase, Object checkpoint, String signal, long deadline) {
        return new Await(phase, DurableJson.value(checkpoint), new WaitCondition(signal, deadline));
    }

    public static Complete complete(String text) {
        return new Complete(new ToolResponse(false, List.of(new Text(text))));
    }

    public static Complete fail(String text) {
        return new Complete(new ToolResponse(true, List.of(new Text(text))));
    }

    /** One re-entrant phase. Writes are staged until the phase decision is committed. */
    public static final class Context {
        private final HarnessContext host;
        private final String callId;
        private final String phase;
        private final JsonNode arguments;
        private final JsonNode checkpoint;
        private final Signal signal;
        private final ExecutionResult execution;
        private final boolean timedOut;
        private final Map<String, ThreadState.Write> writes = new LinkedHashMap<>();

        Context(
                HarnessContext host,
                String callId,
                String phase,
                JsonNode arguments,
                JsonNode checkpoint,
                Signal signal,
                boolean timedOut,
                ExecutionResult execution) {
            this.execution = execution;
            this.host = host;
            this.callId = callId;
            this.phase = phase;
            this.arguments = DurableJson.copy(arguments);
            this.checkpoint = DurableJson.copy(checkpoint);
            this.signal = signal;
            this.timedOut = timedOut;
        }

        public String callId() {
            return callId;
        }

        public ThreadKey thread() {
            return host.lease().thread();
        }

        public String turnId() {
            return host.lease().turnId();
        }

        public long now() {
            return host.now();
        }

        public String phase() {
            return phase;
        }

        public JsonNode arguments() {
            return arguments;
        }

        public JsonNode checkpoint() {
            return checkpoint;
        }

        public Signal signal() {
            return signal;
        }

        public ExecutionResult execution() {
            return execution;
        }

        public boolean timedOut() {
            return timedOut;
        }

        public <T> ThreadState.Value<T> state(ThreadState<T> definition) {
            return host.state(definition);
        }

        public <T> void write(ThreadState<T> definition, long expectedRevision, T value) {
            if (writes.putIfAbsent(definition.name(), definition.write(expectedRevision, value))
                    != null)
                throw new IllegalArgumentException(
                        "State already written in this phase: " + definition.name());
        }

        List<ThreadState.Write> writes() {
            return List.copyOf(writes.values());
        }
    }
}
