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
package io.agentscope.durable.springai;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.AppliedResult;
import io.agentscope.durable.DurableTypes.Commit;
import io.agentscope.durable.DurableTypes.EventInput;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.Frame;
import io.agentscope.durable.DurableTypes.ToolCall;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.WaitCondition;
import io.agentscope.durable.HarnessAdapter;
import io.agentscope.durable.HarnessContext;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.MemoryAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.ToolAdvisor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.MessageAggregator;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallDecision;
import org.springframework.ai.model.tool.ToolCallDecisions;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

/** Spring AI 2.1 integration. The tool loop uses Spring's pause and decision APIs. */
public final class SpringAIAdapter implements HarnessAdapter {
    public enum Mode {
        CALL,
        STREAM
    }

    /** The executor is registered on DurableRuntime. No local effectful callback is invoked. */
    public record Tool(
            ToolDefinition definition,
            String executor,
            boolean confirmation,
            boolean returnDirect) {
        public Tool {
            Objects.requireNonNull(definition);
            DurableJson.text(executor, "executor");
        }
    }

    private final ChatClient client;
    private final Mode mode;
    private final Map<String, Tool> bindings;
    private final ToolCallingManager manager;

    private SpringAIAdapter(
            ChatClient client, Mode mode, Map<String, Tool> bindings, ToolCallingManager manager) {
        this.client = Objects.requireNonNull(client);
        this.mode = Objects.requireNonNull(mode);
        this.bindings = bindings;
        this.manager = manager;
    }

    public static SpringAIAdapter forChatClient(ChatClient client) {
        return forChatClient(client, Mode.CALL);
    }

    /** An opaque client can only be retried as a whole. */
    public static SpringAIAdapter forChatClient(ChatClient client, Mode mode) {
        return new SpringAIAdapter(client, mode, Map.of(), null);
    }

    /** Build a dedicated client. Its only tool advisor pauses every batch before any effect. */
    public static SpringAIAdapter forTools(
            ChatModel model, Mode mode, List<Tool> tools, Advisor... advisors) {
        if (!(model.getOptions() instanceof ToolCallingChatOptions options)
                || (options.getToolCallbacks() != null && !options.getToolCallbacks().isEmpty())
                || tools.isEmpty()) {
            throw new IllegalArgumentException(
                    "Use a tool-capable model without default callbacks and supply explicit tools");
        }
        for (Advisor advisor : advisors) {
            if (advisor instanceof MemoryAdvisor
                    || advisor instanceof ToolAdvisor
                    || (mode == Mode.STREAM && !(advisor instanceof StreamAdvisor))
                    || (mode == Mode.CALL && !(advisor instanceof CallAdvisor))) {
                throw new IllegalArgumentException(
                        "Incompatible advisor for the managed conversation: " + advisor.getName());
            }
        }
        var bindings =
                tools.stream()
                        .collect(
                                Collectors.toUnmodifiableMap(
                                        t -> t.definition().name(), Function.identity()));
        var manager =
                ToolCallingManager.builder()
                        .resolutionFallbackEnabled(false)
                        .unlimitedCallsPerTool()
                        .unlimitedTotalToolCalls()
                        .toolCallConfirmationPolicy((call, metadata) -> true)
                        .build();
        var advisor = ToolCallingAdvisor.builder().toolCallingManager(manager).build();
        var client =
                ChatClient.builder(model)
                        .defaultAdvisors(advisor)
                        .defaultAdvisors(advisors)
                        .defaultTools(callbacks(bindings, Map.of()).toArray())
                        .build();
        return new SpringAIAdapter(client, mode, bindings, manager);
    }

    @Override
    public Capabilities capabilities() {
        return manager == null
                ? new Capabilities(
                        "chat-v1",
                        RecoveryBoundary.NONE,
                        EventDelivery.COMPLETED,
                        false,
                        List.of("text"))
                : new Capabilities(
                        "spring-tools-v1",
                        RecoveryBoundary.TOOL_BOUNDARY,
                        EventDelivery.COMPLETED,
                        true,
                        List.of("text"));
    }

    private record Reply(String text, List<AssistantMessage.ToolCall> calls) {
        AssistantMessage message() {
            return AssistantMessage.builder().content(text).toolCalls(calls).build();
        }
    }

    private record Round(Reply reply, List<ToolResponse> results) {}

    private record Conversation(
            String format,
            String turn,
            String input,
            List<Round> history,
            Reply pending,
            Map<String, Boolean> decisions,
            boolean dispatched) {

        List<Message> messages() {
            List<Message> messages = new ArrayList<>();
            messages.add(new UserMessage(input));
            for (var round : history) {
                messages.add(round.reply().message());
                messages.add(ToolResponseMessage.builder().responses(round.results()).build());
            }
            return messages;
        }

        Conversation waiting(Reply reply, Map<String, Boolean> approvals, boolean sent) {
            return new Conversation(format, turn, input, history, reply, approvals, sent);
        }
    }

    private Conversation restore(Frame frame) {
        if (frame.checkpointMetadata() != null) {
            frame.checkpointMetadata().verify(frame.definition(), frame.checkpoint());
            var saved = DurableJson.convert(frame.checkpoint(), Conversation.class);
            if (!capabilities().stateVersion().equals(saved.format())) {
                throw new DurableException(
                        DurableException.Code.INCOMPATIBLE, "Unsupported Spring conversation");
            }
            if (frame.turn().turnId().equals(saved.turn())) return saved;
        }
        String text =
                StreamSupport.stream(frame.input().required("content").spliterator(), false)
                        .map(part -> part.required("text").asText())
                        .collect(Collectors.joining("\n"));
        return new Conversation(
                capabilities().stateVersion(),
                frame.turn().turnId(),
                text,
                List.of(),
                null,
                Map.of(),
                false);
    }

    @Override
    public void execute(HarnessContext context) {
        var frame = context.initialFrame();
        var state = restore(frame);
        while (true) {
            if (state.dispatched()) {
                state = apply(context, frame, state);
                if (state == null) return;
            }
            if (state.pending() == null) {
                var control = context.verifyControl();
                if (control.cancellationRequested() || control.status() == TurnStatus.PAUSING)
                    return;
                var answer = model(state.messages());
                if (manager == null || !answer.hasToolCalls()) {
                    commit(
                            context,
                            state,
                            TurnStatus.SUCCEEDED,
                            List.of(),
                            List.of(),
                            List.of(),
                            null,
                            List.of(),
                            DurableJson.value(
                                    Objects.requireNonNull(
                                            answer.getText(), "Model returned no text")));
                    return;
                }
                if (!answer.getMedia().isEmpty() || !answer.getReasoning().isEmpty()) {
                    throw new IllegalArgumentException(
                            "Managed tool replies require text and tool calls");
                }
                int total =
                        state.history().stream().mapToInt(r -> r.reply().calls().size()).sum()
                                + answer.getToolCalls().size();
                if (total > 64)
                    throw new IllegalStateException("Spring conversation exceeds 64 tool calls");
                state =
                        state.waiting(
                                new Reply(answer.getText(), answer.getToolCalls()),
                                Map.of(),
                                false);
            }
            if (dispatch(context, frame, state)) return;
            frame = context.frame();
            state = restore(frame);
        }
    }

    private AssistantMessage model(List<Message> messages) {
        var prompt = client.prompt().messages(messages);
        ChatResponse response;
        if (mode == Mode.STREAM) {
            var aggregated = new AtomicReference<ChatResponse>();
            new MessageAggregator()
                    .aggregate(prompt.stream().chatResponse(), aggregated::set)
                    .blockLast();
            response = aggregated.get();
        } else {
            response = prompt.call().chatResponse();
        }
        if (response == null || response.getResults().size() != 1) {
            throw new IllegalStateException("Expected one Spring AI generation");
        }
        return response.getResult().getOutput();
    }

    private static String identity(Conversation state, String key) {
        return "spring-" + DurableJson.hash(List.of(state.turn(), state.history().size(), key));
    }

    private boolean dispatch(HarnessContext context, Frame frame, Conversation state) {
        var decisions = new HashMap<>(state.decisions());
        var consumed = new ArrayList<String>();
        var calls = new ArrayList<ToolCall>();
        var keys = ToolCallDecisions.toolCallKeys(state.pending().message());
        for (int i = 0; i < keys.size(); i++) {
            var key = keys.get(i);
            var call = state.pending().calls().get(i);
            var tool =
                    Objects.requireNonNull(
                            bindings.get(call.name()), "Unregistered Spring tool " + call.name());
            var id = identity(state, key);
            var arguments =
                    DurableJson.parse(
                            call.arguments() == null || call.arguments().isBlank()
                                    ? "{}"
                                    : call.arguments());
            if (!arguments.isObject())
                throw new IllegalArgumentException("Tool arguments must be a JSON object");
            if (tool.confirmation() && !decisions.containsKey(key)) {
                String waitKey = "interaction:" + id;
                var signal =
                        frame.signals().stream().filter(s -> waitKey.equals(s.key())).findFirst();
                if (signal.isEmpty()) {
                    var data =
                            DurableJson.value(
                                    Map.of(
                                            "id",
                                            id,
                                            "requestId",
                                            id,
                                            "turnId",
                                            state.turn(),
                                            "key",
                                            waitKey,
                                            "kind",
                                            "confirmation",
                                            "automatic",
                                            false,
                                            "status",
                                            "pending",
                                            "call",
                                            Map.of("name", call.name(), "arguments", arguments)));
                    commit(
                            context,
                            state.waiting(state.pending(), decisions, false),
                            TurnStatus.WAITING,
                            List.of(),
                            List.of(),
                            consumed,
                            new WaitCondition(waitKey, 0),
                            List.of(new EventInput(id, "interaction.requested", data)),
                            null);
                    return true;
                }
                decisions.put(key, signal.get().value().asBoolean());
                consumed.add(signal.get().id());
            }
            if (decisions.getOrDefault(key, true)) {
                calls.add(new ToolCall(id, tool.executor(), call.name(), arguments));
            }
        }
        var dispatched = state.waiting(state.pending(), decisions, true);
        commit(
                context,
                dispatched,
                calls.isEmpty() ? TurnStatus.RUNNING : TurnStatus.WAITING,
                calls,
                List.of(),
                consumed,
                null,
                List.of(),
                null);
        return !calls.isEmpty();
    }

    private Conversation apply(HarnessContext context, Frame frame, Conversation state) {
        var reply = state.pending().message();
        var keys = ToolCallDecisions.toolCallKeys(reply);
        var decisions = new ArrayList<ToolCallDecision>();
        var results = new HashMap<String, ArrayDeque<String>>();
        var applied = new ArrayList<AppliedResult>();
        for (String key : keys) {
            if (!state.decisions().getOrDefault(key, true)) {
                decisions.add(ToolCallDecision.deny(key));
                continue;
            }
            var id = identity(state, key);
            var execution =
                    frame.tools().stream()
                            .filter(t -> id.equals(t.request().call().callId()) && !t.applied())
                            .findFirst()
                            .orElseThrow();
            var result = execution.result();
            if (!result.state().terminal()) {
                commit(
                        context,
                        state,
                        TurnStatus.WAITING,
                        List.of(),
                        List.of(),
                        List.of(),
                        null,
                        List.of(),
                        null);
                return null;
            }
            var value = result.result();
            var text =
                    result.state() == ExecutionState.SUCCEEDED
                            ? (value.isTextual() ? value.asText() : value.toString())
                            : result.state() + ": " + result.error();
            results.computeIfAbsent(
                            execution.request().call().name(), ignored -> new ArrayDeque<>())
                    .add(text);
            applied.add(new AppliedResult(execution.request().executionId(), null));
            decisions.add(ToolCallDecision.allow(key));
        }
        var options =
                ToolCallingChatOptions.builder()
                        .toolCallbacks(callbacks(bindings, results))
                        .build();
        var output =
                manager.executeToolCalls(
                        new Prompt(state.messages(), options),
                        new ChatResponse(List.of(new Generation(reply))),
                        new ToolCallDecisions(decisions));
        var history = new ArrayList<>(state.history());
        var messages = output.conversationHistory();
        var responses = ((ToolResponseMessage) messages.get(messages.size() - 1)).getResponses();
        history.add(new Round(state.pending(), responses));
        var next =
                new Conversation(
                        state.format(),
                        state.turn(),
                        state.input(),
                        history,
                        null,
                        Map.of(),
                        false);
        var direct = output.returnDirect();
        var answer = responses.stream().map(ToolResponse::responseData).toList();
        commit(
                context,
                next,
                direct ? TurnStatus.SUCCEEDED : TurnStatus.RUNNING,
                List.of(),
                applied,
                List.of(),
                null,
                List.of(),
                direct ? DurableJson.value(answer.size() == 1 ? answer.get(0) : answer) : null);
        return direct ? null : next;
    }

    private static List<ToolCallback> callbacks(
            Map<String, Tool> tools, Map<String, ArrayDeque<String>> results) {
        return tools.values().stream()
                .<ToolCallback>map(
                        tool ->
                                new ToolCallback() {
                                    @Override
                                    public ToolDefinition getToolDefinition() {
                                        return tool.definition();
                                    }

                                    @Override
                                    public ToolMetadata getToolMetadata() {
                                        return ToolMetadata.builder()
                                                .returnDirect(tool.returnDirect())
                                                .build();
                                    }

                                    @Override
                                    public String call(String input) {
                                        var queue = results.get(tool.definition().name());
                                        if (queue == null || queue.isEmpty())
                                            throw new IllegalStateException(
                                                    "No confirmed execution result");
                                        return queue.removeFirst();
                                    }
                                })
                .toList();
    }

    private static void commit(
            HarnessContext context,
            Conversation state,
            TurnStatus status,
            List<ToolCall> calls,
            List<AppliedResult> applied,
            List<String> consumed,
            WaitCondition wait,
            List<EventInput> events,
            JsonNode output) {
        long revision = context.commitRevision();
        var receipt =
                context.commit(
                        new Commit(
                                "spring:" + revision,
                                revision,
                                DurableJson.value(state),
                                calls,
                                applied,
                                consumed,
                                events,
                                status,
                                wait,
                                output,
                                null));
        if (status == TurnStatus.RUNNING && receipt.ownershipReleased()) {
            context.stop();
            throw new DurableException(DurableException.Code.FENCED, "Spring invocation paused");
        }
    }
}
