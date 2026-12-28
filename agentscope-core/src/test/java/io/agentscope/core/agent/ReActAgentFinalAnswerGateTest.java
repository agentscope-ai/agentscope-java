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
package io.agentscope.core.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.event.CustomEvent;
import io.agentscope.core.event.ExceedMaxItersEvent;
import io.agentscope.core.event.ExternalExecutionResultEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.TextBlockEndEvent;
import io.agentscope.core.event.TextBlockStartEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockEndEvent;
import io.agentscope.core.event.ThinkingBlockStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultStartEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.core.hook.PostActingEvent;
import io.agentscope.core.hook.PostReasoningEvent;
import io.agentscope.core.hook.PostSummaryEvent;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.journal.ThreadInteractions;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.SystemMessage;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultMessage;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.FinalAnswerDecision;
import io.agentscope.core.middleware.FinalAnswerInput;
import io.agentscope.core.middleware.FinishReason;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionDecision;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.ConflictPolicy;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.state.State;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.util.JsonUtils;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

/**
 * Behavior tests for the final-answer gate chain: gates are consulted
 * when an output is about to become the call's final answer, decide accept /
 * accept(replacement) / retry, certified delivery withholds live text until the verdict,
 * and the framework enforces the per-call retry fuse.
 *
 * @author shanhongyu
 */
@DisplayName("ReActAgent final-answer gate")
class ReActAgentFinalAnswerGateTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    /** Scripted model returning one response stream per sequential model call, each with usage. */
    private static final class ScriptedModel extends ChatModelBase {
        private final List<Supplier<Flux<ChatResponse>>> scripts;
        private final AtomicInteger idx = new AtomicInteger();

        ScriptedModel(List<Supplier<Flux<ChatResponse>>> scripts) {
            this.scripts = scripts;
        }

        @Override
        public String getModelName() {
            return "scripted";
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            int i = idx.getAndIncrement();
            if (i >= scripts.size()) {
                return Flux.just(textResponse("unexpected"));
            }
            return scripts.get(i).get();
        }

        int callCount() {
            return idx.get();
        }
    }

    /** Model answering from a messages-driven generator; records every round's messages. */
    private static final class GeneratorModel extends ChatModelBase {
        private final Function<List<Msg>, Flux<ChatResponse>> generator;
        private final List<List<Msg>> rounds = new CopyOnWriteArrayList<>();

        GeneratorModel(Function<List<Msg>, Flux<ChatResponse>> generator) {
            this.generator = generator;
        }

        @Override
        public String getModelName() {
            return "generator";
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            rounds.add(List.copyOf(messages));
            return generator.apply(messages);
        }
    }

    /** Gate recording every consultation; decisions come from the policy. */
    static final class GateRecorder implements MiddlewareBase {
        final List<FinalAnswerInput> inputs = new CopyOnWriteArrayList<>();
        private final Function<FinalAnswerInput, FinalAnswerDecision> policy;
        private int order = 1;

        GateRecorder(Function<FinalAnswerInput, FinalAnswerDecision> policy) {
            this.policy = policy;
        }

        /** Rejects candidates containing {@code badText} until {@code maxRetries} is reached. */
        static GateRecorder rejecting(String badText, int maxRetries) {
            return new GateRecorder(
                    input -> {
                        String text = input.candidate().getTextContent();
                        return text != null
                                        && text.contains(badText)
                                        && input.retryCount() < maxRetries
                                ? FinalAnswerDecision.retry(reminder("Please fix the answer."))
                                : FinalAnswerDecision.accept();
                    });
        }

        /** Accepts with a replacement built from the candidate's text by {@code transform}. */
        static GateRecorder transforming(Function<String, String> transform) {
            return new GateRecorder(
                    input ->
                            FinalAnswerDecision.accept(
                                    assistantText(transform.apply(textOf(input)))));
        }

        GateRecorder withOrder(int order) {
            this.order = order;
            return this;
        }

        @Override
        public int order() {
            return order;
        }

        @Override
        public Mono<FinalAnswerDecision> onFinalAnswer(RuntimeContext ctx, FinalAnswerInput input) {
            inputs.add(input);
            return Mono.just(policy.apply(input));
        }

        List<Integer> retryCounts() {
            return inputs.stream().map(FinalAnswerInput::retryCount).toList();
        }

        List<FinishReason> finishReasons() {
            return inputs.stream().map(FinalAnswerInput::finishReason).toList();
        }

        List<String> candidates() {
            return inputs.stream().map(input -> textOf(input)).toList();
        }

        private static String textOf(FinalAnswerInput input) {
            String text = input.candidate().getTextContent();
            return text == null ? "" : text;
        }
    }

    private static final class LocalTool extends ToolBase {
        LocalTool(String name, boolean returnDirect) {
            super(
                    ToolBase.builder()
                            .name(name)
                            .description(name)
                            .inputSchema(schemaFor())
                            .returnDirect(returnDirect));
        }

        @Override
        public Mono<PermissionDecision> checkPermissions(
                Map<String, Object> toolInput, PermissionContextState context) {
            return Mono.just(PermissionDecision.passthrough(getName()));
        }

        @Override
        public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
            return Mono.just(ToolResultBlock.text("tool-output"));
        }
    }

    private static final class AskingTool extends ToolBase {
        AskingTool(String name) {
            super(ToolBase.builder().name(name).description(name).inputSchema(schemaFor()));
        }

        @Override
        public Mono<PermissionDecision> checkPermissions(
                Map<String, Object> toolInput, PermissionContextState context) {
            return Mono.just(PermissionDecision.ask("ask: " + getName()));
        }

        @Override
        public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
            return Mono.just(ToolResultBlock.text("never runs"));
        }
    }

    /** Tool whose execution suspends, deferring the result to the caller. */
    private static final class SuspendingTool extends ToolBase {
        SuspendingTool(String name, boolean returnDirect) {
            super(
                    ToolBase.builder()
                            .name(name)
                            .description(name)
                            .inputSchema(schemaFor())
                            .returnDirect(returnDirect));
        }

        SuspendingTool(String name) {
            this(name, true);
        }

        @Override
        public Mono<PermissionDecision> checkPermissions(
                Map<String, Object> toolInput, PermissionContextState context) {
            return Mono.just(PermissionDecision.passthrough(getName()));
        }

        @Override
        public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
            return Mono.just(ToolResultBlock.suspended(param.getToolUseBlock()));
        }
    }

    private static Map<String, Object> schemaFor() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        Map<String, Object> props = new HashMap<>();
        Map<String, Object> q = new HashMap<>();
        q.put("type", "string");
        props.put("query", q);
        schema.put("properties", props);
        return schema;
    }

    private static ChatResponse textResponse(String text) {
        return ChatResponse.builder()
                .content(List.of(TextBlock.builder().text(text).build()))
                .usage(new ChatUsage(10, 5, 1.0))
                .build();
    }

    private static ChatResponse thinkingTextResponse(String thinking, String text) {
        return ChatResponse.builder()
                .content(
                        List.of(
                                ThinkingBlock.builder().thinking(thinking).build(),
                                TextBlock.builder().text(text).build()))
                .usage(new ChatUsage(10, 5, 1.0))
                .build();
    }

    private static ChatResponse toolUseResponse(String toolId, String toolName) {
        return ChatResponse.builder()
                .content(
                        List.of(
                                ToolUseBlock.builder()
                                        .id(toolId)
                                        .name(toolName)
                                        .input(Map.of("query", "q"))
                                        .build()))
                .usage(new ChatUsage(10, 5, 1.0))
                .build();
    }

    private static Msg reminder(String text) {
        return UserMessage.builder()
                .name("user")
                .content(List.of(TextBlock.builder().text(text).build()))
                .build();
    }

    private static Msg assistantText(String text) {
        return AssistantMessage.builder()
                .name("asst")
                .content(List.of(TextBlock.builder().text(text).build()))
                .build();
    }

    /** Resume payload carrying externally produced tool results, mirroring the HITL pattern. */
    private static Msg externalResultMsg(ToolResultBlock... results) {
        return Msg.builder().role(MsgRole.TOOL).content(List.of(results)).build();
    }

    private static ToolResultBlock successResult(String id, String name, String text) {
        return ToolResultBlock.builder()
                .id(id)
                .name(name)
                .output(TextBlock.builder().text(text).build())
                .state(ToolResultState.SUCCESS)
                .build();
    }

    private static RuntimeContext rc(String userId, String sessionId) {
        return RuntimeContext.builder().userId(userId).sessionId(sessionId).build();
    }

    private static List<String> textDeltas(List<AgentEvent> events) {
        return events.stream()
                .filter(e -> e instanceof TextBlockDeltaEvent)
                .map(e -> ((TextBlockDeltaEvent) e).getDelta())
                .toList();
    }

    private static List<String> thinkingDeltas(List<AgentEvent> events) {
        return events.stream()
                .filter(e -> e instanceof ThinkingBlockDeltaEvent)
                .map(e -> ((ThinkingBlockDeltaEvent) e).getDelta())
                .toList();
    }

    private static List<String> toolResultDeltas(List<AgentEvent> events) {
        return events.stream()
                .filter(e -> e instanceof ToolResultTextDeltaEvent)
                .map(e -> ((ToolResultTextDeltaEvent) e).getDelta())
                .toList();
    }

    // ==== Activation ====

    @Test
    @DisplayName("a plain middleware never activates the guard: live streaming stays intact")
    void plainMiddlewareDoesNotActivateGuard() {
        ScriptedModel model = new ScriptedModel(List.of(() -> Flux.just(textResponse("plain"))));
        // Undeclared activePoints() auto-detects to zero points (no hook overridden); still
        // not a gate.
        MiddlewareBase plain = new MiddlewareBase() {};
        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(model)
                        .toolkit(new Toolkit())
                        .middleware(plain)
                        .build();

        List<AgentEvent> events =
                agent.streamEvents(List.of(new UserMessage("hi"))).collectList().block(TIMEOUT);

        assertNotNull(events);
        assertEquals(List.of("plain"), textDeltas(events), "live text must stream unfiltered");
        assertFalse(
                events.stream()
                        .anyMatch(
                                e ->
                                        e instanceof CustomEvent ce
                                                && ce.getName().startsWith("final_answer.")),
                "no gate events without a gate");
    }

    @Test
    @DisplayName("a middleware overriding onFinalAnswer is a full gate (factual activation)")
    void factImplementedHookActivatesGuard() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(textResponse("raw")),
                                () -> Flux.just(textResponse("clean"))));
        // Gatehood is the factual onFinalAnswer implementation, auto-detected
        // at ON_FINAL_ANSWER — there is no dedicated gate interface.
        MiddlewareBase gate =
                new MiddlewareBase() {
                    @Override
                    public Mono<FinalAnswerDecision> onFinalAnswer(
                            RuntimeContext ctx, FinalAnswerInput input) {
                        return "raw".equals(input.candidate().getTextContent())
                                ? Mono.just(
                                        FinalAnswerDecision.retry(
                                                List.of(new UserMessage("rewrite: no raw dumps"))))
                                : Mono.just(FinalAnswerDecision.accept());
                    }
                };
        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(model)
                        .toolkit(new Toolkit())
                        .middleware(gate)
                        .build();

        List<AgentEvent> events =
                agent.streamEvents(List.of(new UserMessage("hi"))).collectList().block(TIMEOUT);

        assertNotNull(events);
        assertEquals(List.of("clean"), textDeltas(events), "certified content only");
        assertTrue(
                events.stream()
                        .anyMatch(
                                e ->
                                        e instanceof CustomEvent ce
                                                && "final_answer.retry".equals(ce.getName())),
                "the hook-only middleware was consulted as a gate");
    }

    @Test
    @DisplayName("no gate middleware: behavior unchanged")
    void noMiddlewareKeepsBehavior() {
        ScriptedModel model = new ScriptedModel(List.of(() -> Flux.just(textResponse("plain"))));
        ReActAgent agent =
                ReActAgent.builder().name("asst").model(model).toolkit(new Toolkit()).build();

        Msg result = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertNotNull(result);
        assertEquals("plain", result.getTextContent());
        assertEquals(1, model.callCount());
    }

    // ==== Retry semantics ====

    @Test
    @DisplayName(
            "the retry transcript reaches the model's requests only — never the conversation —"
                    + " and is cleared once the answer lands")
    void retryTranscriptReachesTheModelRequestsOnly() {
        GeneratorModel model =
                new GeneratorModel(
                        messages ->
                                messages.size() == 1
                                        ? Flux.just(textResponse("bad answer"))
                                        : Flux.just(textResponse("good answer")));
        // What the call's state held at each consultation, in order.
        List<List<Msg>> pendingAtConsultation = new CopyOnWriteArrayList<>();
        List<Integer> conversationSizeAtConsultation = new CopyOnWriteArrayList<>();
        MiddlewareBase gate =
                new MiddlewareBase() {
                    @Override
                    public Mono<FinalAnswerDecision> onFinalAnswer(
                            RuntimeContext ctx, FinalAnswerInput input) {
                        pendingAtConsultation.add(ctx.getAgentState().getFinalAnswerRetry());
                        conversationSizeAtConsultation.add(ctx.getAgentState().getContext().size());
                        return Mono.just(
                                "bad answer".equals(input.candidate().getTextContent())
                                        ? FinalAnswerDecision.retry(
                                                reminder("Please fix the answer."))
                                        : FinalAnswerDecision.accept());
                    }
                };
        ReActAgent agent = baseBuilder(model).middleware(gate).build();

        Msg result = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertEquals("good answer", result.getTextContent());
        assertEquals(2, model.rounds.size());
        assertNull(
                pendingAtConsultation.get(0),
                "nothing is pending while the first candidate is judged");
        assertEquals(
                List.of("bad answer", "Please fix the answer."),
                texts(pendingAtConsultation.get(1)),
                "the veto leaves the rejected draft and the feedback pending on the call's state");
        assertEquals(
                List.of(1, 1),
                conversationSizeAtConsultation,
                "while the retry is pending, the conversation still holds the question only");
        List<Msg> retryRound = model.rounds.get(1);
        assertEquals(
                List.of("hi", "bad answer", "Please fix the answer."),
                texts(retryRound),
                "the retry round's request carries the transcript behind the conversation");
        assertEquals(
                Boolean.TRUE,
                messageWithText(retryRound, "Please fix the answer.")
                        .getMetadata()
                        .get(Msg.METADATA_SYNTHETIC),
                "the transcript is request-only, like every framework reminder");
        assertEquals(
                List.of("hi", "good answer"),
                texts(agent.getAgentState().getContext()),
                "the conversation holds what was delivered");
        assertNull(
                agent.getAgentState().getFinalAnswerRetry(),
                "the certified answer clears the transcript");
    }

    @Test
    @DisplayName("a retry transcript survives a suspended call: the resumed round still sees it")
    void retryTranscriptSurvivesASuspendedCall() {
        AtomicInteger modelCalls = new AtomicInteger();
        // "draft" (vetoed), then a tool that needs permission (the call suspends), then "fixed".
        GeneratorModel model =
                new GeneratorModel(
                        messages -> {
                            int call = modelCalls.getAndIncrement();
                            return Flux.just(
                                    call == 0
                                            ? textResponse("draft")
                                            : call == 1
                                                    ? toolUseResponse("t1", "guarded")
                                                    : textResponse("fixed"));
                        });
        GateRecorder gate = GateRecorder.rejecting("draft", 1);
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new AskingTool("guarded")))
                        .middleware(gate)
                        .build();

        Msg asking = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertEquals(GenerateReason.PERMISSION_ASKING, asking.getGenerateReason());
        assertEquals(
                List.of("draft", "Please fix the answer."),
                texts(agent.getAgentState().getFinalAnswerRetry()),
                "the transcript is pending when the call suspends");
        assertEquals(
                List.of("hi"),
                texts(agent.getAgentState().getContext()),
                "and the conversation still holds the question only");

        Msg resumed = agent.call(List.of(approvalOf(asking))).block(TIMEOUT);

        assertEquals("fixed", resumed.getTextContent());
        assertEquals(
                List.of("hi", "draft", "Please fix the answer."),
                texts(model.rounds.get(2)),
                "the request built by the resumed call carries the transcript again, behind"
                        + " the tool exchange");
        assertEquals(
                List.of("hi", "fixed"),
                texts(agent.getAgentState().getContext()),
                "the conversation holds the question and the certified answer");
        assertNull(agent.getAgentState().getFinalAnswerRetry());
    }

    @Test
    @DisplayName("a veto in a resumed call adds its round behind the earlier ones")
    void aVetoInAResumedCallKeepsTheEarlierRounds() {
        AtomicInteger modelCalls = new AtomicInteger();
        // "draft" (vetoed), a tool needing permission (the call suspends), "draft" again
        // (vetoed in the resumed call), then "fixed".
        GeneratorModel model =
                new GeneratorModel(
                        messages -> {
                            int call = modelCalls.getAndIncrement();
                            return Flux.just(
                                    call == 1
                                            ? toolUseResponse("t1", "guarded")
                                            : call == 3
                                                    ? textResponse("fixed")
                                                    : textResponse("draft"));
                        });
        GateRecorder gate =
                new GateRecorder(
                        input ->
                                "draft".equals(input.candidate().getTextContent())
                                        ? FinalAnswerDecision.retry(reminder("cite a source"))
                                        : FinalAnswerDecision.accept());
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new AskingTool("guarded")))
                        .middleware(gate)
                        .build();

        Msg asking = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);
        assertEquals(GenerateReason.PERMISSION_ASKING, asking.getGenerateReason());

        Msg certified = agent.call(List.of(approvalOf(asking))).block(TIMEOUT);

        assertEquals("fixed", certified.getTextContent());
        assertEquals(
                List.of("hi", "draft", "cite a source", "draft", "cite a source"),
                texts(model.rounds.get(3)),
                "the round after the resumed call's own veto sees both rejected rounds");
        assertEquals(
                List.of("hi", "fixed"),
                texts(agent.getAgentState().getContext()),
                "the conversation holds the question and the certified answer only");
        assertNull(agent.getAgentState().getFinalAnswerRetry());
    }

    @Test
    @DisplayName("a new user message drops a pending transcript, even while tools are pending")
    void aNewUserMessageDropsTheTranscriptWhileToolsArePending() {
        AtomicInteger modelCalls = new AtomicInteger();
        // "draft" (vetoed), then a tool the caller executes (the call suspends), then "answer".
        GeneratorModel model =
                new GeneratorModel(
                        messages -> {
                            int call = modelCalls.getAndIncrement();
                            return Flux.just(
                                    call == 0
                                            ? textResponse("draft")
                                            : call == 1
                                                    ? toolUseResponse("t1", "ext")
                                                    : textResponse("answer"));
                        });
        GateRecorder gate = GateRecorder.rejecting("draft", 1);
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new SuspendingTool("ext")))
                        .enablePendingToolRecovery(true)
                        .middleware(gate)
                        .build();

        Msg suspended = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);
        assertEquals(GenerateReason.TOOL_SUSPENDED, suspended.getGenerateReason());
        assertEquals(
                2, agent.getAgentState().getFinalAnswerRetry().size(), "pending while suspended");

        Msg answered = agent.call(List.of(new UserMessage("a new question"))).block(TIMEOUT);

        assertEquals("answer", answered.getTextContent());
        assertEquals(
                List.of("hi", "a new question"),
                texts(model.rounds.get(2)),
                "the new question's first request carries nothing of the abandoned retry");
        assertNull(agent.getAgentState().getFinalAnswerRetry());
    }

    @Test
    @DisplayName(
            "a new user message arriving together with the pending tool results also drops the"
                    + " transcript")
    void aNewUserMessageArrivingWithToolResultsDropsTheTranscript() {
        AtomicInteger modelCalls = new AtomicInteger();
        // "draft" (vetoed), then a tool the caller executes (the call suspends), then "answer".
        GeneratorModel model =
                new GeneratorModel(
                        messages -> {
                            int call = modelCalls.getAndIncrement();
                            return Flux.just(
                                    call == 0
                                            ? textResponse("draft")
                                            : call == 1
                                                    ? toolUseResponse("t1", "ext")
                                                    : textResponse("answer"));
                        });
        GateRecorder gate = GateRecorder.rejecting("draft", 1);
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new SuspendingTool("ext", false)))
                        .middleware(gate)
                        .build();

        Msg suspended = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);
        assertEquals(GenerateReason.TOOL_SUSPENDED, suspended.getGenerateReason());
        assertEquals(
                2, agent.getAgentState().getFinalAnswerRetry().size(), "pending while suspended");

        // The caller delivers the result the agent asked for, and writes a message with it.
        Msg answered =
                agent.call(
                                List.of(
                                        externalResultMsg(
                                                successResult("t1", "ext", "raw-ext-result")),
                                        new UserMessage("a new question")))
                        .block(TIMEOUT);

        assertEquals("answer", answered.getTextContent());
        assertEquals(
                List.of("hi", "a new question"),
                texts(model.rounds.get(2)),
                "whatever a user writes counts as a new message: nothing of the abandoned retry"
                        + " reaches the model");
        assertNull(agent.getAgentState().getFinalAnswerRetry());
    }

    @Test
    @DisplayName(
            "a failed call leaves its transcript behind: a re-run starts over, not from its"
                    + " feedback")
    void failedCallLeavesItsTranscriptBehind() {
        GeneratorModel model = new GeneratorModel(messages -> Flux.just(textResponse("draft")));
        GateRecorder gate = new GateRecorder(input -> FinalAnswerDecision.retry(reminder("more")));
        ReActAgent agent = baseBuilder(model).middleware(gate).build();

        assertThrows(
                IllegalStateException.class,
                () -> agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT));
        assertNull(agent.getAgentState().getFinalAnswerRetry());
        assertThrows(IllegalStateException.class, () -> agent.call(List.of()).block(TIMEOUT));

        assertEquals(
                List.of("hi"),
                texts(model.rounds.get(11)),
                "the re-run's first request carries none of the failed call's feedback");
    }

    @Test
    @DisplayName("a turn that ends in an error summary leaves no transcript pending")
    void anErrorSummaryEndsTheTurnWithNoTranscriptPending() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(toolUseResponse("t1", "search")),
                                () -> Flux.just(textResponse("bad summary")),
                                () -> Flux.just(toolUseResponse("t3", "search")),
                                () -> Flux.error(new IllegalStateException("summary model down"))));
        GateRecorder gate = GateRecorder.rejecting("bad", 1);
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new LocalTool("search", false)))
                        .maxIters(2)
                        .middleware(gate)
                        .build();

        Msg result = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertNotNull(result);
        assertEquals(GenerateReason.MAX_ITERATIONS, result.getGenerateReason());
        assertTrue(result.getTextContent().contains("summary model down"), result.getTextContent());
        assertNull(
                agent.getAgentState().getFinalAnswerRetry(),
                "the turn is over, although its answer never passed the gate");
    }

    @Test
    @DisplayName(
            "a stop in the retry round, resumed with no input, takes the summary exit — the"
                    + " resumed step is not the retry's first one")
    void aStopInARetryRoundResumesBoundedByMaxIters() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(textResponse("draft")),
                                () -> Flux.just(toolUseResponse("t1", "search")),
                                () -> Flux.just(textResponse("summary"))));
        GateRecorder gate = GateRecorder.rejecting("draft", 1);
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new LocalTool("search", false)))
                        .maxIters(1)
                        // The journal is what makes the resumed call start past maxIters.
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .middleware(gate)
                        .hook(
                                new Hook() {
                                    @Override
                                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                                        if (event instanceof PostActingEvent post) {
                                            post.stopAgent();
                                        }
                                        return Mono.just(event);
                                    }
                                })
                        .build();
        RuntimeContext ctx = rc("u1", "s1");

        Msg stopped = agent.call(List.of(new UserMessage("hi")), ctx).block(TIMEOUT);
        assertEquals(GenerateReason.ACTING_STOP_REQUESTED, stopped.getGenerateReason());

        Msg resumed = agent.call(List.of(), ctx).block(TIMEOUT);

        assertEquals(GenerateReason.MAX_ITERATIONS, resumed.getGenerateReason());
        assertEquals(
                List.of(FinishReason.FINAL_ANSWER, FinishReason.MAX_ITERATIONS),
                gate.finishReasons(),
                "maxIters bounds the resumed step again, so the gate is consulted once more");
    }

    @Test
    @DisplayName("a stop a hook requests in the retry round keeps the transcript: the turn goes on")
    void aHookStopKeepsTheRetryPending() {
        AtomicInteger calls = new AtomicInteger();
        List<String> replies = List.of("draft", "half", "fixed");
        GeneratorModel model =
                new GeneratorModel(
                        messages -> Flux.just(textResponse(replies.get(calls.getAndIncrement()))));
        GateRecorder gate = GateRecorder.rejecting("draft", 1);
        ReActAgent agent =
                baseBuilder(model)
                        .middleware(gate)
                        .hook(
                                new Hook() {
                                    @Override
                                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                                        if (event instanceof PostReasoningEvent pre
                                                && pre.getReasoningMessage() != null
                                                && "half"
                                                        .equals(
                                                                pre.getReasoningMessage()
                                                                        .getTextContent())) {
                                            pre.stopAgent();
                                        }
                                        return Mono.just(event);
                                    }
                                })
                        .build();

        Msg stopped = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertEquals(GenerateReason.REASONING_STOP_REQUESTED, stopped.getGenerateReason());

        Msg resumed = agent.call(List.of()).block(TIMEOUT);

        assertEquals("fixed", resumed.getTextContent());
        assertEquals(
                List.of("hi", "half", "draft", "Please fix the answer."),
                texts(model.rounds.get(2)),
                "a stop counts as a suspension: the call that goes on with the turn still carries"
                        + " the retry");
        assertNull(agent.getAgentState().getFinalAnswerRetry());
    }

    @Test
    @DisplayName(
            "an append-merge conflict while the turn is suspended keeps its pending transcript")
    void anAppendMergeConflictKeepsThePendingTranscript() {
        InMemoryAgentStateStore store = new InMemoryAgentStateStore();
        store.save(
                "u1",
                "s1",
                "agent_state",
                AgentState.builder().userId("u1").sessionId("s1").build());
        AtomicInteger consultations = new AtomicInteger();
        MiddlewareBase gate =
                new MiddlewareBase() {
                    @Override
                    public Mono<FinalAnswerDecision> onFinalAnswer(
                            RuntimeContext ctx, FinalAnswerInput input) {
                        if (consultations.getAndIncrement() == 0) {
                            // Another writer saves the same session mid-call: the suspension's
                            // save runs into a version conflict.
                            store.save(
                                    "u1",
                                    "s1",
                                    "agent_state",
                                    AgentState.builder()
                                            .userId("u1")
                                            .sessionId("s1")
                                            .addMessage(new UserMessage("concurrent input"))
                                            .build());
                        }
                        return Mono.just(
                                "draft".equals(input.candidate().getTextContent())
                                        ? FinalAnswerDecision.retry(reminder("more"))
                                        : FinalAnswerDecision.accept());
                    }
                };
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(textResponse("draft")),
                                () -> Flux.just(toolUseResponse("t1", "guarded")),
                                () -> Flux.just(textResponse("fixed"))));
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new AskingTool("guarded")))
                        .stateStore(store)
                        .conflictPolicy(ConflictPolicy.APPEND_MERGE)
                        .middleware(gate)
                        .build();
        RuntimeContext ctx = rc("u1", "s1");

        Msg asking = agent.call(List.of(new UserMessage("hi")), ctx).block(TIMEOUT);

        assertEquals(GenerateReason.PERMISSION_ASKING, asking.getGenerateReason());
        AgentState saved = store.get("u1", "s1", "agent_state", AgentState.class).orElseThrow();
        assertEquals(
                List.of("concurrent input", "hi"),
                texts(saved.getContext()),
                "the merged conversation holds the other writer's message and this call's");
        assertEquals(
                List.of("draft", "more"),
                texts(saved.getFinalAnswerRetry()),
                "and the merged state keeps the suspended turn's transcript");
    }

    @Test
    @DisplayName("a request preparer receives the retry transcript as request-only messages")
    void retryTranscriptReachesTheRequestPreparerAsRequestOnlyMessages() {
        GeneratorModel model =
                new GeneratorModel(
                        messages ->
                                messages.size() == 1
                                        ? Flux.just(textResponse("bad answer"))
                                        : Flux.just(textResponse("good answer")));
        List<ModelCallInput> preparedRequests = new CopyOnWriteArrayList<>();
        GateRecorder gate = GateRecorder.rejecting("bad", 1);
        ReActAgent agent =
                baseBuilder(model)
                        .middleware(gate)
                        .modelRequestPreparer(
                                (a, rc, input, id, purpose) -> {
                                    preparedRequests.add(input);
                                    return Mono.just(input);
                                })
                        .build();

        Msg result = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertEquals("good answer", result.getTextContent());
        assertEquals(
                List.of("hi"),
                texts(preparedRequests.get(0).messages()),
                "the first request is the conversation alone");
        List<Msg> retryRequest = preparedRequests.get(1).messages();
        assertEquals(
                List.of("hi", "bad answer", "Please fix the answer."),
                texts(retryRequest),
                "the retry request is the conversation with the transcript behind it");
        assertTrue(
                retryRequest.stream()
                        .filter(message -> !"hi".equals(message.getTextContent()))
                        .allMatch(
                                message ->
                                        Boolean.TRUE.equals(
                                                message.getMetadata().get(Msg.METADATA_SYNTHETIC))),
                "every transcript message is request-only, so a context builder keeps it out"
                        + " of the canonical history");
    }

    @Test
    @DisplayName("gate-managed budget: exhausted policy falls back to a replacement answer")
    void exhaustedPolicyFallsBackToReplacement() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(textResponse("draft 1")),
                                () -> Flux.just(textResponse("draft 2")),
                                () -> Flux.just(textResponse("draft 3"))));
        GateRecorder gate =
                new GateRecorder(
                        input ->
                                input.retryCount() < 2
                                        ? FinalAnswerDecision.retry(reminder("again"))
                                        : FinalAnswerDecision.accept(assistantText("fallback")));
        ReActAgent agent = baseBuilder(model).middleware(gate).build();

        Msg result = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertEquals("fallback", result.getTextContent());
        assertEquals(List.of(0, 1, 2), gate.retryCounts());
        assertEquals(3, model.callCount());
        assertEquals(
                "fallback",
                agent.getAgentState().getContext().stream()
                        .filter(m -> m.getRole() == MsgRole.ASSISTANT)
                        .reduce((first, second) -> second)
                        .map(Msg::getTextContent)
                        .orElse(null),
                "memory must hold the replacement, not the third draft");
        assertTrue(
                agent.getAgentState().getContext().stream()
                        .noneMatch(m -> "draft 3".equals(m.getTextContent())),
                "the never-accepted third draft must not be memorized");
        assertTrue(
                agent.getAgentState().getContext().stream()
                        .noneMatch(m -> "again".equals(m.getTextContent())),
                "the feedback of the vetoed rounds is cleared with them");
    }

    @Test
    @DisplayName("accept(replacement) swaps the returned message and memory")
    void acceptReplacementSwapsReturnAndMemory() {
        ScriptedModel model =
                new ScriptedModel(List.of(() -> Flux.just(textResponse("non-compliant draft"))));
        GateRecorder gate =
                new GateRecorder(input -> FinalAnswerDecision.accept(assistantText("sanitized")));
        ReActAgent agent = baseBuilder(model).middleware(gate).build();

        Msg result = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertEquals("sanitized", result.getTextContent());
        assertTrue(
                agent.getAgentState().getContext().stream()
                        .noneMatch(m -> "non-compliant draft".equals(m.getTextContent())),
                "the original draft must not be memorized");
        assertTrue(
                agent.getAgentState().getContext().stream()
                        .anyMatch(m -> "sanitized".equals(m.getTextContent())));
    }

    @Test
    @DisplayName("a gate completing empty counts as a plain accept")
    void emptyMonoCountsAsAccept() {
        ScriptedModel model = new ScriptedModel(List.of(() -> Flux.just(textResponse("draft"))));
        AtomicInteger consultations = new AtomicInteger();
        MiddlewareBase silent =
                new MiddlewareBase() {
                    @Override
                    public Mono<FinalAnswerDecision> onFinalAnswer(
                            RuntimeContext ctx, FinalAnswerInput input) {
                        consultations.incrementAndGet();
                        return Mono.empty();
                    }
                };
        ReActAgent agent = baseBuilder(model).middleware(silent).build();

        Msg result = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertEquals("draft", result.getTextContent());
        assertEquals(1, consultations.get(), "the silent gate is still consulted once");
    }

    // ==== FinishReason per exit ====

    @Test
    @DisplayName("normal finish passes the gate with FINAL_ANSWER")
    void normalExitReportsFinalAnswer() {
        ScriptedModel model = new ScriptedModel(List.of(() -> Flux.just(textResponse("final"))));
        GateRecorder gate = new GateRecorder(input -> FinalAnswerDecision.accept());
        ReActAgent agent = baseBuilder(model).middleware(gate).build();

        agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertEquals(List.of(FinishReason.FINAL_ANSWER), gate.finishReasons());
    }

    @Test
    @DisplayName("maxIters summary passes the gate with MAX_ITERATIONS and honors replacement")
    void maxItersExitReportsMaxIterationsAndHonorsReplacement() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(toolUseResponse("t1", "search")),
                                () -> Flux.just(toolUseResponse("t2", "search")),
                                () -> Flux.just(textResponse("summary draft"))));
        GateRecorder gate =
                new GateRecorder(input -> FinalAnswerDecision.accept(assistantText("fallback")));
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new LocalTool("search", false)))
                        .maxIters(2)
                        .middleware(gate)
                        .build();

        Msg result = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertEquals(List.of(FinishReason.MAX_ITERATIONS), gate.finishReasons());
        assertEquals("fallback", result.getTextContent());
        assertEquals(GenerateReason.MAX_ITERATIONS, result.getGenerateReason());
        assertTrue(
                agent.getAgentState().getContext().stream()
                        .noneMatch(m -> "summary draft".equals(m.getTextContent())),
                "the replaced summary draft must not be memorized");
        assertTrue(
                agent.getAgentState().getContext().stream()
                        .anyMatch(m -> "fallback".equals(m.getTextContent())),
                "the replacement must be memorized");
        assertEquals(
                30,
                gate.inputs.get(0).cumulativeUsage().getInputTokens(),
                "two tool rounds plus the summary round accumulate usage");
    }

    @Test
    @DisplayName("returnDirect exit passes the gate with RETURN_DIRECT")
    void returnDirectExitReportsReturnDirect() {
        ScriptedModel model =
                new ScriptedModel(List.of(() -> Flux.just(toolUseResponse("t1", "direct"))));
        GateRecorder gate = new GateRecorder(input -> FinalAnswerDecision.accept());
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new LocalTool("direct", true)))
                        .middleware(gate)
                        .build();

        Msg result = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertEquals(List.of(FinishReason.RETURN_DIRECT), gate.finishReasons());
        assertEquals("tool-output", result.getTextContent());
        assertEquals(GenerateReason.TOOL_RETURN_DIRECT, result.getGenerateReason());
    }

    @Test
    @DisplayName(
            "returnDirect: replacement swaps the closing message, placeholder tool_result"
                    + " untouched")
    void returnDirectReplacementSwapsClosingMessageOnly() {
        ScriptedModel model =
                new ScriptedModel(List.of(() -> Flux.just(toolUseResponse("t1", "direct"))));
        GateRecorder gate =
                new GateRecorder(
                        input -> FinalAnswerDecision.accept(assistantText("sanitized tool")));
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new LocalTool("direct", true)))
                        .middleware(gate)
                        .build();

        Msg result = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertEquals("sanitized tool", result.getTextContent());
        assertEquals(
                GenerateReason.TOOL_RETURN_DIRECT,
                result.getGenerateReason(),
                "a replacement at the returnDirect exit keeps the exit's reason");
        assertTrue(
                agent.getAgentState().getContext().stream()
                        .anyMatch(m -> "sanitized tool".equals(m.getTextContent())),
                "the replacement must be memorized");
        assertTrue(
                agent.getAgentState().getContext().stream()
                        .noneMatch(m -> "tool-output".equals(m.getTextContent())),
                "the original closing message must not be memorized");
        assertEquals(
                1,
                agent.getAgentState().getContext().stream()
                        .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                        .filter(
                                b ->
                                        b.getOutput().stream()
                                                .anyMatch(
                                                        t ->
                                                                t instanceof TextBlock tb
                                                                        && tb.getText()
                                                                                .startsWith(
                                                                                        "Tool call"
                                                                                            + " completed")))
                        .count(),
                "the pairing-slot placeholder must stay untouched");
    }

    @Test
    @DisplayName("returnDirect: retry re-enters reasoning and the model sees the closing candidate")
    void returnDirectRetryReEntersReasoning() {
        GeneratorModel model =
                new GeneratorModel(
                        messages ->
                                messages.size() == 1
                                        ? Flux.just(toolUseResponse("t1", "direct"))
                                        : Flux.just(textResponse("regenerated")));
        GateRecorder gate =
                new GateRecorder(
                        input ->
                                "tool-output".equals(input.candidate().getTextContent())
                                        ? FinalAnswerDecision.retry(reminder("rewrite please"))
                                        : FinalAnswerDecision.accept());
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new LocalTool("direct", true)))
                        .middleware(gate)
                        .build();

        Msg result = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertEquals("regenerated", result.getTextContent());
        assertEquals(2, model.rounds.size());
        assertEquals(
                List.of(FinishReason.RETURN_DIRECT, FinishReason.FINAL_ANSWER),
                gate.finishReasons());
        List<Msg> retryRound = model.rounds.get(1);
        Msg replayed = messageWithText(retryRound, "tool-output");
        Msg feedback = messageWithText(retryRound, "rewrite please");
        assertNotNull(replayed, "the closing candidate must be replayed to the model");
        assertNotNull(feedback, "the injected reminder must be replayed to the model");
        assertNull(
                replayed.getMetadata().get(MessageMetadataKeys.TOOL_RETURN_DIRECT),
                "a rejected closing message is no longer a delivered tool result");
        assertNotEquals(
                GenerateReason.TOOL_RETURN_DIRECT,
                replayed.getGenerateReason(),
                "nor does it keep the exit's reason");
        assertEquals(
                Boolean.TRUE,
                feedback.getMetadata().get(Msg.METADATA_SYNTHETIC),
                "the feedback is request-only, not the user's words");
        assertEquals(
                List.of("hi", "regenerated"),
                texts(agent.getAgentState().getContext()),
                "the conversation holds the question and the certified answer");
        assertNull(
                agent.getAgentState().getFinalAnswerRetry(),
                "nothing of the retry is left pending");
    }

    // ==== Interrupt-like exits never pass the gate ====

    @Test
    @DisplayName("permission HITL suspension does not pass the gate")
    void hitlSuspensionSkipsGate() {
        ScriptedModel model =
                new ScriptedModel(List.of(() -> Flux.just(toolUseResponse("t1", "guarded"))));
        GateRecorder gate = new GateRecorder(input -> FinalAnswerDecision.accept());
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new AskingTool("guarded")))
                        .middleware(gate)
                        .build();

        Msg result = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertEquals(GenerateReason.PERMISSION_ASKING, result.getGenerateReason());
        assertTrue(gate.inputs.isEmpty(), "a suspension is not a final answer");
    }

    // ==== Interaction with maxIters and structured output ====

    @Test
    @DisplayName("retry re-entry ignores maxIters")
    void retryReEntryIgnoresMaxIters() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(textResponse("v1")),
                                () -> Flux.just(textResponse("v2"))));
        GateRecorder gate = GateRecorder.rejecting("v1", 1);
        ReActAgent agent = baseBuilder(model).maxIters(1).middleware(gate).build();

        Msg result = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertEquals("v2", result.getTextContent());
        assertEquals(2, model.callCount(), "the retry round must not be cut short by maxIters");
    }

    @Test
    @DisplayName("gate fires only after the structured-output forced retries settle")
    void gateFiresAfterStructuredOutputForcedRetries() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(textResponse("r1")),
                                () -> Flux.just(textResponse("r2")),
                                () -> Flux.just(textResponse("r3")),
                                () -> Flux.just(textResponse("final text"))));
        GateRecorder gate = new GateRecorder(input -> FinalAnswerDecision.accept());
        ReActAgent agent = baseBuilder(model).middleware(gate).build();

        Msg result =
                agent.call(List.of(new UserMessage("hi")), WeatherResponse.class).block(TIMEOUT);

        assertEquals("final text", result.getTextContent());
        assertEquals(4, model.callCount(), "1 initial + 3 forced generate_response retries");
        assertEquals(List.of(0), gate.retryCounts(), "gate consulted exactly once, at the end");
        assertEquals(List.of(FinishReason.FINAL_ANSWER), gate.finishReasons());
        // Every forced-retry round's refusal stays in memory, like any finished round.
        for (String refusal : List.of("r1", "r2", "r3")) {
            assertTrue(
                    agent.getAgentState().getContext().stream()
                            .anyMatch(m -> refusal.equals(m.getTextContent())),
                    "refusal round '" + refusal + "' must be memorized");
        }
    }

    // ==== Chain semantics ====

    @Test
    @DisplayName("transforms compose: each gate receives its predecessor's output")
    void transformsComposeThroughTheChain() {
        ScriptedModel model =
                new ScriptedModel(List.of(() -> Flux.just(textResponse("raw draft"))));
        GateRecorder sanitizer = GateRecorder.transforming(text -> "sanitized<" + text + ">");
        GateRecorder signer = GateRecorder.transforming(text -> text + "<signed>");
        ReActAgent agent =
                baseBuilder(model)
                        .middlewares(List.of(sanitizer.withOrder(5), signer.withOrder(1)))
                        .build();

        Msg result = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertEquals("sanitized<raw draft><signed>", result.getTextContent());
        assertEquals(List.of("raw draft"), sanitizer.candidates());
        assertEquals(
                List.of("sanitized<raw draft>"),
                signer.candidates(),
                "the tail gate sees the head gate's replacement");
        assertTrue(
                agent.getAgentState().getContext().stream()
                        .noneMatch(m -> "raw draft".equals(m.getTextContent())),
                "the untransformed draft must not be memorized");
    }

    @Test
    @DisplayName("vetoes do not short-circuit: one round, all feedback merged in chain order")
    void vetoesMergeFeedbackInOneRound() {
        GeneratorModel model =
                new GeneratorModel(
                        messages ->
                                messages.size() == 1
                                        ? Flux.just(textResponse("draft"))
                                        : Flux.just(textResponse("fixed")));
        GateRecorder head =
                new GateRecorder(
                        input ->
                                "draft".equals(input.candidate().getTextContent())
                                        ? FinalAnswerDecision.retry(reminder("fix-A"))
                                        : FinalAnswerDecision.accept());
        GateRecorder tail =
                new GateRecorder(
                        input ->
                                "draft".equals(input.candidate().getTextContent())
                                        ? FinalAnswerDecision.retry(reminder("fix-B"))
                                        : FinalAnswerDecision.accept());
        ReActAgent agent =
                baseBuilder(model)
                        .middlewares(List.of(head.withOrder(5), tail.withOrder(1)))
                        .build();

        List<AgentEvent> events =
                agent.streamEvents(List.of(new UserMessage("hi"))).collectList().block(TIMEOUT);

        assertNotNull(events);
        Msg result =
                events.stream()
                        .filter(e -> e instanceof AgentResultEvent)
                        .map(e -> ((AgentResultEvent) e).getResult())
                        .findFirst()
                        .orElse(null);
        assertNotNull(result);
        assertEquals("fixed", result.getTextContent());
        assertEquals(1, head.retryCounts().stream().filter(c -> c > 0).count());
        assertEquals(
                1,
                events.stream()
                        .filter(
                                e ->
                                        e instanceof CustomEvent ce
                                                && "final_answer.retry".equals(ce.getName()))
                        .count(),
                "one round with two vetoes counts as a single retry");
        assertEquals(
                List.of("hi", "draft", "fix-A", "fix-B"),
                texts(model.rounds.get(1)),
                "both gates' feedback enters the retry round in chain order behind the draft");
        assertEquals(
                List.of("hi", "fixed"),
                texts(agent.getAgentState().getContext()),
                "the conversation holds what was delivered; nothing of the retry enters it");
    }

    @Test
    @DisplayName(
            "dead round: a veto after a transform discards the transform and retries the original")
    void deadRoundDiscardsTransformAndRetriesOriginal() {
        GeneratorModel model =
                new GeneratorModel(
                        messages ->
                                messages.size() == 1
                                        ? Flux.just(textResponse("bad draft"))
                                        : Flux.just(textResponse("good draft")));
        GateRecorder sanitizer = GateRecorder.transforming(text -> "sanitized<" + text + ">");
        GateRecorder checker =
                new GateRecorder(
                        input ->
                                input.retryCount() == 0
                                        ? FinalAnswerDecision.retry(reminder("rewrite"))
                                        : FinalAnswerDecision.accept());
        ReActAgent agent =
                baseBuilder(model)
                        .middlewares(List.of(sanitizer.withOrder(5), checker.withOrder(1)))
                        .build();

        Msg result = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertEquals("sanitized<good draft>", result.getTextContent());
        assertEquals(
                List.of("sanitized<bad draft>", "sanitized<good draft>"),
                checker.candidates(),
                "the veto gate judges the transformed working draft");
        assertEquals(
                List.of("hi", "bad draft", "rewrite"),
                texts(model.rounds.get(1)),
                "the retry round gets the model's original draft, never the dead round's"
                        + " transform");
        assertEquals(
                List.of("hi", "sanitized<good draft>"),
                texts(agent.getAgentState().getContext()),
                "the conversation holds what was delivered; nothing of the retry enters it");
        assertEquals(2, model.rounds.size(), "one retry round only");
    }

    @Test
    @DisplayName("ordering: veto-first judges the model's original words")
    void vetoFirstJudgesTheOriginal() {
        ScriptedModel model = new ScriptedModel(List.of(() -> Flux.just(textResponse("raw"))));
        GateRecorder checker = new GateRecorder(input -> FinalAnswerDecision.accept());
        GateRecorder sanitizer = GateRecorder.transforming(text -> "sanitized<" + text + ">");
        ReActAgent agent =
                baseBuilder(model)
                        .middlewares(List.of(checker.withOrder(5), sanitizer.withOrder(1)))
                        .build();

        agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertEquals(List.of("raw"), checker.candidates(), "the head veto sees the original");
    }

    // ==== Fuse ====

    @Test
    @DisplayName("the 11th veto trips the fuse: the call fails closed with nothing delivered")
    void eleventhVetoFailsClosed() {
        List<Supplier<Flux<ChatResponse>>> scripts = new ArrayList<>();
        for (int i = 0; i < 11; i++) {
            scripts.add(() -> Flux.just(textResponse("draft")));
        }
        ScriptedModel model = new ScriptedModel(scripts);
        GateRecorder gate = new GateRecorder(input -> FinalAnswerDecision.retry(reminder("more")));
        ReActAgent agent = baseBuilder(model).middleware(gate).build();

        IllegalStateException error =
                assertThrows(
                        IllegalStateException.class,
                        () -> agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT));
        assertTrue(error.getMessage().contains("retry limit"));
        assertEquals(11, gate.inputs.size(), "10 honored retries, then the 11th veto trips");
        assertEquals(10, gate.inputs.get(10).retryCount());
        assertEquals(11, model.callCount(), "no 12th round after the fuse");
    }

    @Test
    @DisplayName("fused call streams zero text and no result event")
    void fusedCallStreamsZeroText() {
        List<Supplier<Flux<ChatResponse>>> scripts = new ArrayList<>();
        for (int i = 0; i < 11; i++) {
            scripts.add(() -> Flux.just(textResponse("draft")));
        }
        ScriptedModel model = new ScriptedModel(scripts);
        GateRecorder gate = new GateRecorder(input -> FinalAnswerDecision.retry(reminder("more")));
        ReActAgent agent = baseBuilder(model).middleware(gate).build();

        List<AgentEvent> events = new ArrayList<>();
        IllegalStateException error =
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                agent.streamEvents(List.of(new UserMessage("hi")))
                                        .doOnNext(events::add)
                                        .collectList()
                                        .block(TIMEOUT));
        assertTrue(error.getMessage().contains("retry limit"));
        assertTrue(textDeltas(events).isEmpty(), "no uncertified text may ever leave");
        assertTrue(thinkingDeltas(events).isEmpty());
        assertFalse(
                events.stream().anyMatch(e -> e instanceof AgentResultEvent),
                "a fused call has no result event");
    }

    // ==== Certified delivery over the stream ====

    @Test
    @DisplayName("certified delivery: zero live text, then reviewing → certified burst → result")
    void certifiedDeliveryWithholdsLiveText() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(() -> Flux.just(thinkingTextResponse("pondering", "the answer"))));
        GateRecorder gate = new GateRecorder(input -> FinalAnswerDecision.accept());
        ReActAgent agent = baseBuilder(model).middleware(gate).build();

        List<AgentEvent> events =
                agent.streamEvents(List.of(new UserMessage("hi"))).collectList().block(TIMEOUT);

        assertNotNull(events);
        int reviewingIdx = indexOfCustom(events, "final_answer.reviewing");
        int endIdx = indexOf(events, ModelCallEndEvent.class);
        int textStartIdx = indexOf(events, TextBlockStartEvent.class);
        int thinkingIdx = indexOf(events, ThinkingBlockDeltaEvent.class);
        int textIdx = indexOf(events, TextBlockDeltaEvent.class);
        int resultIdx = indexOf(events, AgentResultEvent.class);
        assertTrue(reviewingIdx >= 0, "a reviewing placeholder must precede the verdict");
        assertTrue(endIdx < reviewingIdx, "ModelCallEnd still fires live");
        assertTrue(reviewingIdx < thinkingIdx, "certified thinking projects after reviewing");
        assertTrue(thinkingIdx < textIdx, "certified thinking precedes certified text");
        assertTrue(textIdx < resultIdx, "certified text precedes the result event");
        assertTrue(textStartIdx > reviewingIdx, "no live text may precede the verdict");
        // Four-way consistency: stream thinking/text ≡ result ≡ memory tail.
        Msg result = ((AgentResultEvent) events.get(resultIdx)).getResult();
        assertEquals(List.of("pondering"), thinkingDeltas(events));
        assertEquals(List.of("the answer"), textDeltas(events));
        assertEquals("the answer", result.getTextContent());
        assertEquals(
                "the answer",
                agent.getAgentState().getContext().stream()
                        .filter(m -> m.getRole() == MsgRole.ASSISTANT)
                        .reduce((first, second) -> second)
                        .map(Msg::getTextContent)
                        .orElse(null));
    }

    @Test
    @DisplayName("certified thinking projects the accepted message's thinking, not the original")
    void certifiedThinkingProjectsAcceptedContent() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(() -> Flux.just(thinkingTextResponse("secret thoughts", "draft"))));
        GateRecorder gate =
                new GateRecorder(input -> FinalAnswerDecision.accept(assistantText("clean")));
        ReActAgent agent = baseBuilder(model).middleware(gate).build();

        List<AgentEvent> events =
                agent.streamEvents(List.of(new UserMessage("hi"))).collectList().block(TIMEOUT);

        assertNotNull(events);
        List<String> thinking = thinkingDeltas(events);
        List<String> text = textDeltas(events);
        assertTrue(
                thinking.stream().noneMatch(t -> t.contains("secret")),
                "the original thinking must never leave");
        assertTrue(text.stream().noneMatch(t -> t.contains("draft")));
        assertTrue(text.contains("clean"), "the certified text projects instead");
    }

    @Test
    @DisplayName("reject round streams no text or thinking, only the retry marker")
    void rejectRoundStreamsNoText() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(thinkingTextResponse("musing", "draft")),
                                () -> Flux.just(textResponse("fixed"))));
        GateRecorder gate = GateRecorder.rejecting("draft", 1);
        ReActAgent agent = baseBuilder(model).middleware(gate).build();

        List<AgentEvent> events =
                agent.streamEvents(List.of(new UserMessage("hi"))).collectList().block(TIMEOUT);

        assertNotNull(events);
        assertEquals(
                List.of("fixed"),
                textDeltas(events),
                "only the certified second round reaches the stream");
        assertTrue(thinkingDeltas(events).isEmpty(), "reject-round thinking stays internal");
        CustomEvent retryEvent =
                (CustomEvent) events.get(indexOfCustom(events, "final_answer.retry"));
        assertEquals(1, retryEvent.getValue().get("retryCount"));
        assertEquals("FINAL_ANSWER", retryEvent.getValue().get("finishReason"));
        assertFalse(
                retryEvent.getValue().containsKey("text"),
                "the retry telemetry must not carry candidate text");
    }

    @Test
    @DisplayName("returnDirect closing text publishes only after the gate, gate or not")
    void returnDirectClosingTextPublishesPostGate() {
        ScriptedModel model =
                new ScriptedModel(List.of(() -> Flux.just(toolUseResponse("t1", "direct"))));
        GateRecorder gate =
                new GateRecorder(
                        input -> FinalAnswerDecision.accept(assistantText("certified tool")));
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new LocalTool("direct", true)))
                        .middleware(gate)
                        .build();

        List<AgentEvent> events =
                agent.streamEvents(List.of(new UserMessage("hi"))).collectList().block(TIMEOUT);

        assertNotNull(events);
        int reviewingIdx = indexOfCustom(events, "final_answer.reviewing");
        int textIdx = indexOf(events, TextBlockDeltaEvent.class);
        int resultIdx = indexOf(events, AgentResultEvent.class);
        assertTrue(reviewingIdx >= 0 && reviewingIdx < textIdx, "closing text waits for the gate");
        assertEquals(List.of("certified tool"), textDeltas(events));
        assertTrue(textIdx < resultIdx);
        TextBlockDeltaEvent delta = (TextBlockDeltaEvent) events.get(textIdx);
        assertEquals(
                GenerateReason.TOOL_RETURN_DIRECT.name(),
                delta.getMetadata().get(AgentEvent.METADATA_GENERATE_REASON),
                "the projection keeps the TOOL_RETURN_DIRECT audit marker");
    }

    @Test
    @DisplayName("without a gate the returnDirect closing text streams exactly as before")
    void returnDirectWithoutGateStreamsAsBefore() {
        ScriptedModel model =
                new ScriptedModel(List.of(() -> Flux.just(toolUseResponse("t1", "direct"))));
        ReActAgent agent =
                baseBuilder(model).toolkit(toolkitWith(new LocalTool("direct", true))).build();

        List<AgentEvent> events =
                agent.streamEvents(List.of(new UserMessage("hi"))).collectList().block(TIMEOUT);

        assertNotNull(events);
        assertEquals(List.of("tool-output"), textDeltas(events));
    }

    @Test
    @DisplayName("a rejected returnDirect batch never streams its raw tool output")
    void returnDirectToolContentWithheldUntilVerdict() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(toolUseResponse("t1", "direct")),
                                () -> Flux.just(textResponse("regenerated"))));
        GateRecorder gate =
                new GateRecorder(
                        input ->
                                "tool-output".equals(input.candidate().getTextContent())
                                        ? FinalAnswerDecision.retry(reminder("rewrite please"))
                                        : FinalAnswerDecision.accept());
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new LocalTool("direct", true)))
                        .middleware(gate)
                        .build();

        List<AgentEvent> events =
                agent.streamEvents(List.of(new UserMessage("hi"))).collectList().block(TIMEOUT);

        assertNotNull(events);
        assertTrue(
                toolResultDeltas(events).stream().noneMatch("tool-output"::equals),
                "the raw tool output must never reach the public stream");
        assertTrue(
                events.stream().anyMatch(e -> e instanceof ToolResultStartEvent),
                "the tool lifecycle still streams");
        assertTrue(
                events.stream().anyMatch(e -> e instanceof ToolResultEndEvent),
                "the tool lifecycle still streams");
        assertEquals(
                List.of("regenerated"),
                textDeltas(events),
                "only the retry round's certified text ships");
    }

    @Test
    @DisplayName(
            "an accepted returnDirect batch delivers its content only via the certified projection")
    void returnDirectToolContentDeliveredByProjectionOnAccept() {
        ScriptedModel model =
                new ScriptedModel(List.of(() -> Flux.just(toolUseResponse("t1", "direct"))));
        GateRecorder gate = new GateRecorder(input -> FinalAnswerDecision.accept());
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new LocalTool("direct", true)))
                        .middleware(gate)
                        .build();

        List<AgentEvent> events =
                agent.streamEvents(List.of(new UserMessage("hi"))).collectList().block(TIMEOUT);

        assertNotNull(events);
        assertTrue(toolResultDeltas(events).isEmpty(), "no live tool content under a gate");
        assertEquals(
                List.of("tool-output"), textDeltas(events), "the verdict projection carries it");
    }

    // ==== External returnDirect resume under a gate ====

    @Test
    @DisplayName("external returnDirect resume: the raw result event ships only past the verdict")
    void externalReturnDirectResultEventWaitsForTheVerdict() {
        ScriptedModel model =
                new ScriptedModel(List.of(() -> Flux.just(toolUseResponse("tc1", "ext"))));
        GateRecorder gate = new GateRecorder(input -> FinalAnswerDecision.accept());
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new SuspendingTool("ext")))
                        .middleware(gate)
                        .build();

        Msg suspended = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);
        assertNotNull(suspended);
        assertEquals(GenerateReason.TOOL_SUSPENDED, suspended.getGenerateReason());

        List<AgentEvent> events =
                agent.streamEvents(
                                List.of(
                                        externalResultMsg(
                                                successResult("tc1", "ext", "raw-ext-result"))))
                        .collectList()
                        .block(TIMEOUT);

        assertNotNull(events);
        int resultIdx = indexOf(events, ExternalExecutionResultEvent.class);
        int textIdx = indexOf(events, TextBlockDeltaEvent.class);
        assertTrue(resultIdx >= 0, "the accepted result event ships past the verdict");
        assertTrue(
                textIdx >= 0 && resultIdx < textIdx,
                "the result event precedes the certified projection");
    }

    @Test
    @DisplayName(
            "external returnDirect resume: a rejected candidate never ships the raw result event")
    void externalReturnDirectRejectNeverShipsRawResultEvent() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(toolUseResponse("tc1", "ext")),
                                () -> Flux.just(textResponse("regenerated"))));
        GateRecorder gate =
                new GateRecorder(
                        input ->
                                "raw-ext-result".equals(input.candidate().getTextContent())
                                        ? FinalAnswerDecision.retry(reminder("rewrite please"))
                                        : FinalAnswerDecision.accept());
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new SuspendingTool("ext")))
                        .middleware(gate)
                        .build();

        Msg suspended = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);
        assertNotNull(suspended);
        assertEquals(GenerateReason.TOOL_SUSPENDED, suspended.getGenerateReason());

        List<AgentEvent> events =
                agent.streamEvents(
                                List.of(
                                        externalResultMsg(
                                                successResult("tc1", "ext", "raw-ext-result"))))
                        .collectList()
                        .block(TIMEOUT);

        assertNotNull(events);
        assertEquals(
                -1,
                indexOf(events, ExternalExecutionResultEvent.class),
                "a rejected candidate's raw results never reach the public stream");
        assertEquals(
                List.of("regenerated"),
                textDeltas(events),
                "the retry round's certified text ships instead");
    }

    // ==== Recovered returnDirect turn under a gate ====

    @Test
    @DisplayName("recovered returnDirect turn: the closing message is certified, no model call")
    void recoveredReturnDirectTurnIsCertifiedWithoutAModelCall() {
        ScriptedModel model = new ScriptedModel(List.of());
        GateRecorder gate = new GateRecorder(input -> FinalAnswerDecision.accept());
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new LocalTool("direct", true)))
                        .middleware(gate)
                        .build();
        RuntimeContext ctx = interruptedReturnDirectTurn(agent);

        Msg recovered = agent.call(List.of(new UserMessage("hi")), ctx).block(TIMEOUT);

        assertNotNull(recovered);
        assertEquals("tool-output", recovered.getTextContent());
        assertEquals(GenerateReason.TOOL_RETURN_DIRECT, recovered.getGenerateReason());
        assertEquals(
                List.of(FinishReason.RETURN_DIRECT),
                gate.finishReasons(),
                "the recovered closing message passes the gate like the in-framework exit");
        assertEquals(0, model.callCount(), "the replacement Brain reasons no further");
        List<Msg> context = agent.getAgentState(ctx).getContext();
        assertEquals(
                "tool-output",
                context.get(context.size() - 1).getTextContent(),
                "the certified closing message is what lands in memory");
        List<String> toolTexts =
                context.stream()
                        .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                        .map(
                                result ->
                                        result.getOutput().stream()
                                                .filter(TextBlock.class::isInstance)
                                                .map(TextBlock.class::cast)
                                                .map(TextBlock::getText)
                                                .reduce("", (a, b) -> a + b))
                        .toList();
        assertEquals(1, toolTexts.size(), "the recovered turn keeps its single tool result");
        assertTrue(
                toolTexts.get(0).startsWith("Tool call completed"),
                "the committed result is persisted placeholder-shaped, like the in-framework"
                        + " path");
        assertNull(agent.getAgentState(ctx).getReturnDirectTurn(), "the marker is consumed");
    }

    @Test
    @DisplayName("recovered returnDirect turn: a veto re-enters reasoning past maxIters")
    void recoveredReturnDirectVetoReEntersReasoning() {
        GeneratorModel model =
                new GeneratorModel(messages -> Flux.just(textResponse("regenerated")));
        GateRecorder gate =
                new GateRecorder(
                        input ->
                                "tool-output".equals(input.candidate().getTextContent())
                                        ? FinalAnswerDecision.retry(reminder("rewrite please"))
                                        : FinalAnswerDecision.accept());
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new LocalTool("direct", true)))
                        .maxIters(1)
                        .middleware(gate)
                        .build();
        RuntimeContext ctx = interruptedReturnDirectTurn(agent);

        Msg result = agent.call(List.of(new UserMessage("hi")), ctx).block(TIMEOUT);

        assertNotNull(result);
        assertEquals("regenerated", result.getTextContent());
        assertEquals(
                List.of(FinishReason.RETURN_DIRECT, FinishReason.FINAL_ANSWER),
                gate.finishReasons());
        assertEquals(1, model.rounds.size(), "only the retry round reaches the model");
        assertEquals(
                List.of("hi", "tool-output", "rewrite please"),
                texts(model.rounds.get(0)),
                "rejected closing message, then the reminder, reach the retry round");
        List<Msg> context = agent.getAgentState(ctx).getContext();
        assertEquals(
                List.of("hi", "regenerated"),
                texts(context),
                "the certified answer closes the turn; nothing of the retry is in the"
                        + " conversation");
    }

    /**
     * Leaves the session the way a Brain failover finds a returnDirect turn whose action result
     * was committed before its closing answer: the tool call and its result are in context, no
     * closing message follows, and the turn is marked for returnDirect finalization — the
     * marker the journal's recovery projection sets. Returns the context of that same turn.
     */
    private static RuntimeContext interruptedReturnDirectTurn(ReActAgent agent) {
        String turnId = "turn-1";
        RuntimeContext ctx =
                RuntimeContext.builder().userId("u").sessionId("recovered").turnId(turnId).build();
        List<Msg> context = agent.getAgentState(ctx).contextMutable();
        context.add(new UserMessage("hi"));
        context.add(
                AssistantMessage.builder()
                        .name("asst")
                        .content(
                                List.of(
                                        ToolUseBlock.builder()
                                                .id("t1")
                                                .name("direct")
                                                .input(Map.of("query", "q"))
                                                .build()))
                        .build());
        // The journal's recovery projection commits the action result as a ToolResultMessage
        // under a recovered id; finalization pairs it with the call by the result's id.
        context.add(
                ToolResultMessage.builder()
                        .id("recovered_t1")
                        .result(successResult("t1", "direct", "tool-output"))
                        .build());
        agent.getAgentState(ctx).setReturnDirectTurn(turnId);
        return ctx;
    }

    // ==== Usage accumulation ====

    @Test
    @DisplayName("cumulativeUsage sums every attempt and retryCount advances")
    void cumulativeUsageSumsAcrossRetries() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () ->
                                        Flux.just(
                                                ChatResponse.builder()
                                                        .content(
                                                                List.of(
                                                                        TextBlock.builder()
                                                                                .text("draft 1")
                                                                                .build()))
                                                        .usage(
                                                                ChatUsage.builder()
                                                                        .inputTokens(10)
                                                                        .outputTokens(5)
                                                                        .cachedTokens(8)
                                                                        .time(1.0)
                                                                        .build())
                                                        .build()),
                                () -> Flux.just(textResponse("draft 2")),
                                () -> Flux.just(textResponse("draft 3"))));
        GateRecorder gate = GateRecorder.rejecting("draft", 2);
        ReActAgent agent = baseBuilder(model).middleware(gate).build();

        agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertEquals(List.of(0, 1, 2), gate.retryCounts());
        assertEquals(10, gate.inputs.get(0).cumulativeUsage().getInputTokens());
        assertEquals(20, gate.inputs.get(1).cumulativeUsage().getInputTokens());
        assertEquals(30, gate.inputs.get(2).cumulativeUsage().getInputTokens());
        assertTrue(gate.inputs.get(0).cumulativeUsage().hasCachedTokens());
        assertEquals(8, gate.inputs.get(1).cumulativeUsage().getCachedTokens());
        assertFalse(gate.inputs.get(1).cumulativeUsage().hasCachedTokens());
        assertFalse(gate.inputs.get(2).cumulativeUsage().hasCachedTokens());
    }

    @Test
    void cumulativeCacheReadIsIncompleteWhenEitherCompletedRoundOmitsUsage() {
        ChatUsage known =
                ChatUsage.builder().inputTokens(100).outputTokens(20).cachedTokens(80).build();
        for (boolean knownFirst : new boolean[] {false, true}) {
            assertCumulativeCacheRead(knownFirst ? known : null, knownFirst ? null : known);
        }
        assertCumulativeCacheRead(null, null);
    }

    @Test
    void cumulativeCacheReadPreservesPresenceAfterMessageJsonRoundTrip() {
        ChatUsage missing = ChatUsage.builder().inputTokens(100).outputTokens(20).build();
        ChatUsage reportedZero =
                ChatUsage.builder().inputTokens(100).outputTokens(20).cachedTokens(0).build();
        ChatUsage reportedPositive =
                ChatUsage.builder().inputTokens(100).outputTokens(20).cachedTokens(80).build();

        for (boolean metadata : new boolean[] {false, true}) {
            ChatUsage restoredMissing = roundTripUsageInMessage(missing, metadata);
            ChatUsage restoredZero = roundTripUsageInMessage(reportedZero, metadata);
            ChatUsage restoredPositive = roundTripUsageInMessage(reportedPositive, metadata);
            assertEquals(missing, restoredMissing);
            assertEquals(reportedZero, restoredZero);
            assertEquals(reportedPositive, restoredPositive);

            assertRestoredCumulativeCacheRead(restoredZero, restoredZero, 0, true);
            assertRestoredCumulativeCacheRead(restoredZero, restoredMissing, 0, false);
            assertRestoredCumulativeCacheRead(restoredMissing, restoredZero, 0, false);
            assertRestoredCumulativeCacheRead(restoredPositive, restoredMissing, 80, false);
            assertRestoredCumulativeCacheRead(restoredMissing, restoredPositive, 80, false);
            assertRestoredCumulativeCacheRead(restoredPositive, restoredZero, 80, true);
        }
    }

    private static ChatUsage roundTripUsageInMessage(ChatUsage usage, boolean metadata) {
        Msg.Builder builder = Msg.builder().role(MsgRole.ASSISTANT).textContent("reply");
        if (metadata) {
            builder.metadata(Map.of(MessageMetadataKeys.CHAT_USAGE, usage));
        } else {
            builder.usage(usage);
        }
        var codec = JsonUtils.getJsonCodec();
        return codec.fromJson(codec.toJson(builder.build()), Msg.class).getChatUsage();
    }

    private static void assertRestoredCumulativeCacheRead(
            ChatUsage first, ChatUsage second, int expectedCachedTokens, boolean expectedReported) {
        GateRecorder gate = recordCumulativeCacheRead(first, second);
        ChatUsage total = gate.inputs.get(1).cumulativeUsage();
        assertNotNull(total);
        assertEquals(expectedReported, total.hasCachedTokens());
        assertEquals(expectedCachedTokens, total.getCachedTokens());
        assertEquals(200, total.getInputTokens());
        assertEquals(40, total.getOutputTokens());
        assertEquals(240, total.getTotalTokens());
    }

    private static GateRecorder recordCumulativeCacheRead(ChatUsage first, ChatUsage second) {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () ->
                                        Flux.just(
                                                ChatResponse.builder()
                                                        .content(
                                                                List.of(
                                                                        TextBlock.builder()
                                                                                .text("draft")
                                                                                .build()))
                                                        .usage(first)
                                                        .build()),
                                () ->
                                        Flux.just(
                                                ChatResponse.builder()
                                                        .content(
                                                                List.of(
                                                                        TextBlock.builder()
                                                                                .text("accepted")
                                                                                .build()))
                                                        .usage(second)
                                                        .build())));
        GateRecorder gate = GateRecorder.rejecting("draft", 1);
        ReActAgent agent = baseBuilder(model).middleware(gate).build();

        agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertEquals(List.of(0, 1), gate.retryCounts());
        return gate;
    }

    private static void assertCumulativeCacheRead(ChatUsage first, ChatUsage second) {
        GateRecorder gate = recordCumulativeCacheRead(first, second);
        ChatUsage firstTotal = gate.inputs.get(0).cumulativeUsage();
        if (first == null) {
            assertNull(firstTotal);
        } else {
            assertTrue(firstTotal.hasCachedTokens());
        }
        ChatUsage finalTotal = gate.inputs.get(1).cumulativeUsage();
        if (first == null && second == null) {
            assertNull(finalTotal);
        } else {
            assertNotNull(finalTotal);
            assertFalse(finalTotal.hasCachedTokens());
            assertEquals(80, finalTotal.getCachedTokens());
            assertEquals(120, finalTotal.getTotalTokens());
        }
    }

    // ==== Concurrency isolation ====

    @Test
    @DisplayName("parallel calls on one agent keep their retry budgets separate")
    void parallelCallsIsolateRetryBudgets() throws Exception {
        GeneratorModel model =
                new GeneratorModel(
                        messages ->
                                Flux.just(
                                        textResponse(
                                                messages.stream()
                                                                .map(Msg::getTextContent)
                                                                .anyMatch(
                                                                        t ->
                                                                                t != null
                                                                                        && t
                                                                                                .startsWith(
                                                                                                        "Please"
                                                                                                            + " fix"))
                                                        ? "good"
                                                        : "draft")));
        GateRecorder gate =
                new GateRecorder(
                        input ->
                                "draft".equals(input.candidate().getTextContent())
                                        ? FinalAnswerDecision.retry(reminder("Please fix it."))
                                        : FinalAnswerDecision.accept());
        ReActAgent agent = baseBuilder(model).middleware(gate).build();

        CompletableFuture<Msg> first =
                agent.call(List.of(new UserMessage("a")), rc("u1", "s1"))
                        .subscribeOn(Schedulers.parallel())
                        .toFuture();
        CompletableFuture<Msg> second =
                agent.call(List.of(new UserMessage("b")), rc("u2", "s2"))
                        .subscribeOn(Schedulers.parallel())
                        .toFuture();
        Msg firstResult = first.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        Msg secondResult = second.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);

        assertEquals("good", firstResult.getTextContent());
        assertEquals("good", secondResult.getTextContent());
        assertEquals(4, gate.inputs.size(), "two consultations per call");
        assertEquals(2, gate.inputs.stream().filter(i -> i.retryCount() == 0).count());
        // Each call saw its own retry counter go 0 → 1; no cross-call leakage.
        assertEquals(2, gate.inputs.stream().filter(i -> i.retryCount() == 1).count());
    }

    @Test
    @DisplayName("one shared gate instance serves two different agents concurrently in isolation")
    void sharedGateInstanceServesTwoAgentsConcurrently() throws Exception {
        // Middleware-level singleton: the same gate instance, registered on two different
        // agents (at different chain positions), consulted by concurrent calls — the
        // hook carries no agent, so nothing can leak across agents by construction.
        GeneratorModel modelA =
                new GeneratorModel(
                        messages ->
                                Flux.just(
                                        textResponse(
                                                messages.stream()
                                                                .map(Msg::getTextContent)
                                                                .anyMatch(
                                                                        t ->
                                                                                t != null
                                                                                        && t
                                                                                                .startsWith(
                                                                                                        "Please"
                                                                                                            + " fix"))
                                                        ? "good"
                                                        : "draft")));
        GeneratorModel modelB =
                new GeneratorModel(
                        messages ->
                                Flux.just(
                                        textResponse(
                                                messages.stream()
                                                                .map(Msg::getTextContent)
                                                                .anyMatch(
                                                                        t ->
                                                                                t != null
                                                                                        && t
                                                                                                .startsWith(
                                                                                                        "Please"
                                                                                                            + " fix"))
                                                        ? "good"
                                                        : "draft")));
        GateRecorder gate =
                new GateRecorder(
                        input ->
                                "draft".equals(input.candidate().getTextContent())
                                        ? FinalAnswerDecision.retry(reminder("Please fix it."))
                                        : FinalAnswerDecision.accept());
        ReActAgent agentA = baseBuilder(modelA).middleware(gate).build();
        ReActAgent agentB =
                baseBuilder(modelB).middleware(new MiddlewareBase() {}).middleware(gate).build();

        CompletableFuture<Msg> first =
                agentA.call(List.of(new UserMessage("a")), rc("u1", "s1"))
                        .subscribeOn(Schedulers.parallel())
                        .toFuture();
        CompletableFuture<Msg> second =
                agentB.call(List.of(new UserMessage("b")), rc("u2", "s2"))
                        .subscribeOn(Schedulers.parallel())
                        .toFuture();
        Msg firstResult = first.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        Msg secondResult = second.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);

        assertEquals("good", firstResult.getTextContent());
        assertEquals("good", secondResult.getTextContent());
        assertEquals(4, gate.inputs.size(), "two consultations per agent's call");
        assertEquals(2, gate.inputs.stream().filter(i -> i.retryCount() == 0).count());
        assertEquals(2, gate.inputs.stream().filter(i -> i.retryCount() == 1).count());
    }

    // ==== Server-tool embedded candidates ====

    @Test
    @DisplayName("candidate with embedded server-tool results replays through retry")
    void serverToolEmbeddedCandidateReplaysThroughRetry() {
        ToolUseBlock serverUse =
                ToolUseBlock.builder()
                        .id("srv1")
                        .name("web_search")
                        .input(Map.of("query", "q"))
                        .metadata(Map.of(ToolUseBlock.METADATA_SERVER_TOOL, true))
                        .build();
        ToolResultBlock serverResult =
                ToolResultBlock.builder()
                        .id("srv1")
                        .name("web_search")
                        .output(List.of(TextBlock.builder().text("search hit").build()))
                        .metadata(Map.of(ToolResultBlock.METADATA_SERVER_TOOL, true))
                        .state(ToolResultState.SUCCESS)
                        .build();
        GeneratorModel model =
                new GeneratorModel(
                        messages ->
                                messages.size() == 1
                                        ? Flux.just(
                                                ChatResponse.builder()
                                                        .content(
                                                                List.of(
                                                                        serverUse,
                                                                        serverResult,
                                                                        TextBlock.builder()
                                                                                .text("draft")
                                                                                .build()))
                                                        .usage(new ChatUsage(10, 5, 1.0))
                                                        .build())
                                        : Flux.just(textResponse("good")));
        GateRecorder gate = GateRecorder.rejecting("draft", 1);
        ReActAgent agent = baseBuilder(model).middleware(gate).build();

        Msg result = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertEquals("good", result.getTextContent());
        assertEquals(List.of(0, 1), gate.retryCounts());
        Msg replayed =
                model.rounds.get(1).stream()
                        .filter(m -> m.getContentBlocks(ToolUseBlock.class).size() == 1)
                        .findFirst()
                        .orElse(null);
        assertNotNull(replayed, "the embedded candidate must be replayed to the model");
        assertEquals(1, replayed.getContentBlocks(ToolResultBlock.class).size());
        assertTrue(
                replayed.getContentBlocks(ToolUseBlock.class).get(0).isServerTool(),
                "the replayed candidate keeps its server-tool call");
        assertEquals(
                "draft",
                replayed.getTextContent(),
                "the replayed candidate keeps its text block alongside the tool blocks");
    }

    // ==== Loop shape and edge cases ====

    @Test
    @DisplayName("summary-exit retry that produces tool calls re-hits maxIters and re-summarizes")
    void summaryRetryLoopShapeReSummarizes() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(toolUseResponse("t1", "search")),
                                () -> Flux.just(toolUseResponse("t2", "search")),
                                () -> Flux.just(textResponse("bad summary")),
                                () -> Flux.just(toolUseResponse("t3", "search")),
                                () -> Flux.just(textResponse("final summary"))));
        GateRecorder gate = GateRecorder.rejecting("bad", 1);
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new LocalTool("search", false)))
                        .maxIters(2)
                        .middleware(gate)
                        .build();

        Msg result = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertEquals("final summary", result.getTextContent());
        assertEquals(5, model.callCount());
        assertEquals(
                List.of(FinishReason.MAX_ITERATIONS, FinishReason.MAX_ITERATIONS),
                gate.finishReasons(),
                "the re-entered round acted, hit maxIters again, and passed the gate as a new"
                        + " summary");
        assertEquals(List.of(0, 1), gate.retryCounts());
    }

    @Test
    @DisplayName("a gate middleware error fails the call without memorizing the candidate")
    void gateErrorFailsTheCall() {
        ScriptedModel model = new ScriptedModel(List.of(() -> Flux.just(textResponse("draft"))));
        IllegalStateException boom = new IllegalStateException("checker down");
        GateRecorder gate =
                new GateRecorder(
                        input -> {
                            throw boom;
                        });
        ReActAgent agent = baseBuilder(model).middleware(gate).build();

        IllegalStateException error =
                assertThrows(
                        IllegalStateException.class,
                        () -> agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT));
        assertEquals("checker down", error.getMessage());
        assertTrue(
                agent.getAgentState().getContext().stream()
                        .noneMatch(m -> "draft".equals(m.getTextContent())),
                "the candidate must not be memorized when the gate fails");
    }

    @Test
    @DisplayName("a gate middleware error at the MAX_ITERATIONS exit fails the call")
    void gateErrorAtSummaryExitFailsCall() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(toolUseResponse("t1", "search")),
                                () -> Flux.just(textResponse("summary draft"))));
        GateRecorder gate =
                new GateRecorder(
                        input -> {
                            throw new IllegalStateException("checker down");
                        });
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new LocalTool("search", false)))
                        .maxIters(1)
                        .middleware(gate)
                        .build();

        IllegalStateException error =
                assertThrows(
                        IllegalStateException.class,
                        () -> agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT));
        assertEquals("checker down", error.getMessage());
        assertEquals(
                List.of(FinishReason.MAX_ITERATIONS),
                gate.finishReasons(),
                "the gate must have been consulted on the summary candidate");
    }

    @Test
    @DisplayName(
            "a model failure in a summary-exit retry round fails the call, not an error summary")
    void modelErrorInSummaryRetryRoundFailsCall() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(toolUseResponse("t1", "search")),
                                () -> Flux.just(textResponse("bad summary")),
                                () -> Flux.error(new IllegalStateException("model down"))));
        GateRecorder gate = GateRecorder.rejecting("bad", 1);
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new LocalTool("search", false)))
                        .maxIters(1)
                        .middleware(gate)
                        .build();

        IllegalStateException error =
                assertThrows(
                        IllegalStateException.class,
                        () -> agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT));
        assertEquals("model down", error.getMessage());
    }

    @Test
    @DisplayName(
            "retry with an empty list: nothing enters the conversation, the request still ends"
                    + " with a user turn")
    void emptyRetryListReEntersWithoutReminder() {
        GeneratorModel model =
                new GeneratorModel(
                        messages ->
                                Flux.just(textResponse(messages.size() == 1 ? "draft" : "fixed")));
        GateRecorder gate =
                new GateRecorder(
                        input ->
                                "draft".equals(input.candidate().getTextContent())
                                        ? FinalAnswerDecision.retry(List.of())
                                        : FinalAnswerDecision.accept());
        ReActAgent agent = baseBuilder(model).middleware(gate).build();

        Msg result = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertEquals("fixed", result.getTextContent());
        assertEquals(2, model.rounds.size());
        assertTrue(
                agent.getAgentState().getContext().stream()
                        .noneMatch(
                                m ->
                                        m.getRole() == MsgRole.USER
                                                && !"hi".equals(m.getTextContent())),
                "no reminder is injected into the conversation on an empty retry");
        List<Msg> retryRequest = model.rounds.get(1);
        assertEquals("draft", retryRequest.get(1).getTextContent());
        assertEquals(
                MsgRole.USER,
                retryRequest.get(retryRequest.size() - 1).getRole(),
                "the retry request still ends with a user turn — a bare rejection notice —"
                        + " so no provider reads the rejected draft as a prefix to continue");
    }

    @Test
    @DisplayName("the transcript rides a re-summary request behind the summary instruction")
    void summaryRetryCarriesTheTranscriptBehindTheInstruction() {
        AtomicInteger modelCalls = new AtomicInteger();
        // Two tool rounds reach maxIters, the summary is vetoed, the retry round acts and
        // re-hits maxIters, the second summary passes.
        GeneratorModel model =
                new GeneratorModel(
                        messages -> {
                            int call = modelCalls.getAndIncrement();
                            return Flux.just(
                                    call == 2
                                            ? textResponse("bad summary")
                                            : call == 4
                                                    ? textResponse("final summary")
                                                    : toolUseResponse("t" + call, "search"));
                        });
        GateRecorder gate = GateRecorder.rejecting("bad", 1);
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new LocalTool("search", false)))
                        .maxIters(2)
                        .middleware(gate)
                        .build();

        Msg result = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertEquals("final summary", result.getTextContent());
        List<String> seen = texts(model.rounds.get(4));
        int instruction =
                seen.indexOf(
                        seen.stream()
                                .filter(text -> text.startsWith("You have failed to generate"))
                                .findFirst()
                                .orElseThrow());
        assertEquals(
                List.of("bad summary", "Please fix the answer."),
                seen.subList(seen.size() - 2, seen.size()),
                "the transcript closes the request");
        assertTrue(
                instruction >= 0 && instruction < seen.size() - 2,
                "behind the summary instruction: " + seen);
    }

    // ==== Retry transcript ====

    @Test
    @DisplayName(
            "a failed call leaves nothing pending outside the conversation; a new user message"
                    + " starts clean")
    void aFailedCallStaysOutOfTheConversationAndANewMessageStartsClean() {
        AtomicInteger modelCalls = new AtomicInteger();
        GeneratorModel model =
                new GeneratorModel(
                        messages ->
                                Flux.just(
                                        textResponse(
                                                modelCalls.getAndIncrement() == 12
                                                        ? "good"
                                                        : "draft")));
        GateRecorder gate =
                new GateRecorder(
                        input ->
                                "draft".equals(input.candidate().getTextContent())
                                        ? FinalAnswerDecision.retry(reminder("more"))
                                        : FinalAnswerDecision.accept());
        ReActAgent agent = baseBuilder(model).middleware(gate).build();

        // The first call trips the fuse: nothing is delivered and the call fails.
        IllegalStateException error =
                assertThrows(
                        IllegalStateException.class,
                        () -> agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT));
        assertTrue(error.getMessage().contains("retry limit"), error.getMessage());

        assertEquals(
                List.of("hi"),
                texts(agent.getAgentState().getContext()),
                "nothing of the failed episode is in the conversation");
        assertNull(agent.getAgentState().getFinalAnswerRetry(), "or left pending on the state");

        Msg result = agent.call(List.of(new UserMessage("again"))).block(TIMEOUT);

        assertEquals("good", result.getTextContent());
        assertEquals(
                List.of("hi", "again"),
                texts(model.rounds.get(11)),
                "the new turn's first request carries nothing of the failed one");
        assertEquals(
                List.of("hi", "again", "draft", "more"),
                texts(model.rounds.get(12)),
                "this call's own veto starts a fresh transcript");
        assertEquals(
                List.of("hi", "again", "good"),
                texts(agent.getAgentState().getContext()),
                "the certified answer leaves nothing behind, in the conversation or the state");
        assertNull(agent.getAgentState().getFinalAnswerRetry());
    }

    // ==== Legacy hook interplay ====

    @Test
    @DisplayName("legacy PostReasoning rewrite reaches the gate and memory")
    void legacyHookRewriteReachesGate() {
        ScriptedModel model = new ScriptedModel(List.of(() -> Flux.just(textResponse("draft"))));
        GateRecorder gate = new GateRecorder(input -> FinalAnswerDecision.accept());
        ReActAgent agent =
                baseBuilder(model)
                        .middleware(gate)
                        .hook(
                                new Hook() {
                                    @Override
                                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                                        if (event instanceof PostReasoningEvent pre
                                                && pre.getReasoningMessage() != null
                                                && "draft"
                                                        .equals(
                                                                pre.getReasoningMessage()
                                                                        .getTextContent())) {
                                            pre.setReasoningMessage(assistantText("rewritten"));
                                        }
                                        return Mono.just(event);
                                    }
                                })
                        .build();

        Msg result = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertEquals("rewritten", result.getTextContent());
        assertEquals("rewritten", gate.inputs.get(0).candidate().getTextContent());
        assertTrue(
                agent.getAgentState().getContext().stream()
                        .noneMatch(m -> "draft".equals(m.getTextContent())),
                "the pre-gate rewrite wins over the raw draft");
    }

    @Test
    @DisplayName("legacy gotoReasoning takes precedence over the gate on a terminal round")
    void legacyGotoReasoningTakesPrecedenceOverGate() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(textResponse("draft")),
                                () -> Flux.just(textResponse("fixed"))));
        GateRecorder gate = new GateRecorder(input -> FinalAnswerDecision.accept());
        ReActAgent agent =
                baseBuilder(model)
                        .middleware(gate)
                        .hook(
                                new Hook() {
                                    @Override
                                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                                        if (event instanceof PostReasoningEvent pre
                                                && "draft"
                                                        .equals(
                                                                pre.getReasoningMessage()
                                                                        .getTextContent())) {
                                            pre.gotoReasoning(reminder("legacy reroute"));
                                        }
                                        return Mono.just(event);
                                    }
                                })
                        .build();

        Msg result = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertEquals("fixed", result.getTextContent());
        assertEquals(2, model.callCount());
        assertEquals(
                1,
                gate.inputs.size(),
                "the goto branch bypasses the gate for that candidate; only the re-entry's"
                        + " final answer passes it");
        assertEquals("fixed", gate.inputs.get(0).candidate().getTextContent());
    }

    // ==== Review of 2026-12-11 ====

    @Test
    @DisplayName(
            "without a gate, an interrupt raised after the reasoning stream still delivers the"
                    + " answer")
    void plainAgentInterruptedAfterReasoningDeliversTheAnswer() {
        ScriptedModel model = new ScriptedModel(List.of(() -> Flux.just(textResponse("plain"))));
        AtomicReference<ReActAgent> self = new AtomicReference<>();
        // Same point as GracefulShutdownMiddleware: the interrupt lands once the reasoning
        // stream has completed.
        MiddlewareBase interruptAfterReasoning =
                new MiddlewareBase() {
                    @Override
                    public Flux<AgentEvent> onReasoning(
                            Agent agent,
                            RuntimeContext ctx,
                            ReasoningInput input,
                            Function<ReasoningInput, Flux<AgentEvent>> next) {
                        return next.apply(input).doOnComplete(() -> self.get().interrupt(ctx));
                    }
                };
        ReActAgent agent = baseBuilder(model).middleware(interruptAfterReasoning).build();
        self.set(agent);

        Msg result = agent.call(List.of(new UserMessage("hi")), rc("u1", "s1")).block(TIMEOUT);

        assertEquals("plain", result.getTextContent());
        assertEquals(
                List.of("hi", "plain"), texts(agent.getAgentState(rc("u1", "s1")).getContext()));
    }

    @Test
    @DisplayName(
            "fallback structured output: an explicit null for an optional field is accepted, as on"
                    + " main")
    void fallbackStructuredOutputAcceptsExplicitNullOptionalField() {
        Map<String, Object> response = new HashMap<>();
        response.put("location", "Paris");
        response.put("temperature", "21C");
        response.put("condition", null);
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () ->
                                        Flux.just(
                                                soToolResponse(
                                                        "so1", Map.of("response", response)))));
        ReActAgent agent = baseBuilder(model).build();

        Msg result =
                agent.call(List.of(new UserMessage("hi")), WeatherResponse.class).block(TIMEOUT);

        assertNotNull(
                result.getStructuredData(WeatherResponse.class),
                "the tool input already passed validation: re-validating the output rejects what it"
                        + " allowed");
    }

    @Test
    @DisplayName("external returnDirect resume: a veto still resolves the journal interaction")
    void externalReturnDirectVetoResolvesTheJournalInteraction() {
        InMemoryThreadJournalStore store = new InMemoryThreadJournalStore();
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(toolUseResponse("tc1", "ext")),
                                () -> Flux.just(textResponse("regenerated"))));
        GateRecorder gate =
                new GateRecorder(
                        input ->
                                input.candidate().getTextContent().contains("raw-ext-result")
                                        ? FinalAnswerDecision.retry(reminder("rewrite please"))
                                        : FinalAnswerDecision.accept());
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new SuspendingTool("ext")))
                        .threadJournalStore(store)
                        .middleware(gate)
                        .build();
        RuntimeContext ctx = rc("u1", "s1");

        Msg suspended = agent.call(List.of(new UserMessage("hi")), ctx).block(TIMEOUT);
        assertEquals(GenerateReason.TOOL_SUSPENDED, suspended.getGenerateReason());
        assertEquals(
                1, ThreadInteractions.pending(agent.threadJournal(ctx)).size(), "result awaited");

        List<AgentEvent> events =
                agent.streamEvents(
                                List.of(
                                        externalResultMsg(
                                                successResult("tc1", "ext", "raw-ext-result"))),
                                ctx)
                        .collectList()
                        .block(TIMEOUT);

        assertEquals(
                -1,
                indexOf(events, ExternalExecutionResultEvent.class),
                "the raw result still never reaches the public stream");
        assertTrue(
                ThreadInteractions.pending(agent.threadJournal(ctx)).isEmpty(),
                "but the supplied result did resolve the interaction, whatever the verdict");
    }

    @Test
    @DisplayName(
            "native structured output: a gate error at the maxIters exit fails without fallback")
    void nativeGateErrorAtMaxItersExitFailsWithoutFallback() {
        NativeScriptedModel model =
                new NativeScriptedModel(
                        List.of(
                                () -> Flux.just(toolUseResponse("t1", "search")),
                                () -> Flux.just(toolUseResponse("t2", "search")),
                                () ->
                                        Flux.just(
                                                textResponse(
                                                        "{\"location\":\"Paris\",\"temperature\":"
                                                                + "\"21C\"}"))));
        MiddlewareBase bomb =
                new MiddlewareBase() {
                    @Override
                    public Mono<FinalAnswerDecision> onFinalAnswer(
                            RuntimeContext ctx, FinalAnswerInput input) {
                        return Mono.error(new IllegalStateException("gate down"));
                    }
                };
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new LocalTool("search", false)))
                        .maxIters(2)
                        .middleware(bomb)
                        .build();

        IllegalStateException error =
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                agent.call(List.of(new UserMessage("hi")), WeatherResponse.class)
                                        .block(TIMEOUT));

        assertEquals("gate down", error.getMessage());
        assertEquals(3, model.callCount(), "a gate verdict must never trigger the fallback re-run");
    }

    @Test
    @DisplayName(
            "native structured output: a replacement breaking the JSON contract fails the call")
    void nativeInvalidReplacementFailsClosed() {
        NativeScriptedModel model =
                new NativeScriptedModel(
                        List.of(
                                () ->
                                        Flux.just(
                                                textResponse(
                                                        "{\"location\":\"Paris\",\"temperature\":"
                                                                + "\"21C\"}"))));
        GateRecorder gate =
                new GateRecorder(input -> FinalAnswerDecision.accept(assistantText("not json")));
        ReActAgent agent = baseBuilder(model).middleware(gate).build();

        IllegalArgumentException error =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                agent.call(List.of(new UserMessage("hi")), WeatherResponse.class)
                                        .block(TIMEOUT));

        assertTrue(error.getMessage().contains("not valid JSON"), error.getMessage());
        assertEquals(1, model.callCount(), "a replacement breaking the contract fails closed");
    }

    @Test
    @DisplayName("a user interrupt ends the turn: nothing of the retry stays pending")
    void userInterruptEndsTheTurnWithNothingPending() {
        AtomicReference<ReActAgent> self = new AtomicReference<>();
        RuntimeContext ctx = rc("u1", "s1");
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(textResponse("draft")),
                                () ->
                                        Flux.defer(
                                                () -> {
                                                    self.get().interrupt(ctx);
                                                    return Flux.just(textResponse("half"));
                                                })));
        GateRecorder gate = GateRecorder.rejecting("draft", 1);
        ReActAgent agent = baseBuilder(model).middleware(gate).build();
        self.set(agent);

        Msg result = agent.call(List.of(new UserMessage("hi")), ctx).block(TIMEOUT);

        assertEquals(GenerateReason.INTERRUPTED, result.getGenerateReason());
        assertNull(
                agent.getAgentState(ctx).getFinalAnswerRetry(),
                "the turn is over: a later call must not pick up its feedback");
    }

    @Test
    @DisplayName("a turn that ends without a certified landing leaves no transcript in the store")
    void endedTurnLeavesNoTranscriptInTheStateStore() {
        AtomicInteger modelCalls = new AtomicInteger();
        GeneratorModel model =
                new GeneratorModel(
                        messages -> {
                            int call = modelCalls.getAndIncrement();
                            if (call == 0) return Flux.just(textResponse("draft"));
                            if (call == 1) return Flux.just(toolUseResponse("t1", "search"));
                            if (call == 2)
                                return Flux.error(new IllegalStateException("summary model down"));
                            return Flux.just(textResponse("answer"));
                        });
        GateRecorder gate = GateRecorder.rejecting("draft", 1);
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new LocalTool("search", false)))
                        .maxIters(2)
                        .stateStore(new SerializingStore())
                        .middleware(gate)
                        .build();
        RuntimeContext ctx = rc("u1", "s1");

        Msg result = agent.call(List.of(new UserMessage("hi")), ctx).block(TIMEOUT);

        assertEquals(GenerateReason.MAX_ITERATIONS, result.getGenerateReason());

        // Every call reloads the saved state: the transcript must not come back with it.
        agent.call(List.of(), ctx).block(TIMEOUT);

        assertEquals(
                List.of("hi", result.getTextContent()),
                texts(model.rounds.get(3)),
                "the call that went on after the finished turn saw none of its retry");
    }

    /** A store that really serializes, so a later call cannot see later in-memory mutations. */
    private static final class SerializingStore extends InMemoryAgentStateStore {
        private static State copy(State value) {
            return value instanceof AgentState state
                    ? AgentState.fromJsonString(state.toJson())
                    : value;
        }

        @Override
        public void save(String userId, String sessionId, String key, State value) {
            super.save(userId, sessionId, key, copy(value));
        }

        @Override
        public long saveIfVersion(
                String userId, String sessionId, String key, State value, long expectedVersion) {
            return super.saveIfVersion(userId, sessionId, key, copy(value), expectedVersion);
        }
    }

    // ==== Helpers ====

    private static int indexOf(List<AgentEvent> events, Class<?> type) {
        for (int i = 0; i < events.size(); i++) {
            if (type.isInstance(events.get(i))) {
                return i;
            }
        }
        return -1;
    }

    private static int indexOfCustom(List<AgentEvent> events, String name) {
        for (int i = 0; i < events.size(); i++) {
            if (events.get(i) instanceof CustomEvent ce && name.equals(ce.getName())) {
                return i;
            }
        }
        return -1;
    }

    private static Toolkit toolkitWith(ToolBase... tools) {
        Toolkit tk = new Toolkit();
        for (ToolBase t : tools) {
            tk.registerAgentTool(t);
        }
        return tk;
    }

    private static ReActAgent.Builder baseBuilder(ChatModelBase model) {
        return ReActAgent.builder().name("asst").model(model).toolkit(new Toolkit()).maxIters(10);
    }

    /** The message a caller sends to approve the tool calls an asking result carries. */
    private static Msg approvalOf(Msg asking) {
        Map<String, Object> metadata = new HashMap<>();
        metadata.put(
                Msg.METADATA_CONFIRM_RESULTS,
                List.of(
                        new ConfirmResult(
                                true,
                                asking.getContentBlocks(ToolUseBlock.class).get(0),
                                null,
                                null)));
        return Msg.builder()
                .name("user")
                .role(MsgRole.USER)
                .textContent("[confirm]")
                .metadata(metadata)
                .build();
    }

    /** Texts of the user and assistant messages, in order; messages without text are left out. */
    private static List<String> texts(List<Msg> messages) {
        return messages.stream()
                .filter(m -> m.getRole() == MsgRole.USER || m.getRole() == MsgRole.ASSISTANT)
                .map(Msg::getTextContent)
                .filter(text -> !text.isEmpty())
                .toList();
    }

    /** The first message whose text is {@code text}, or {@code null}. */
    private static Msg messageWithText(List<Msg> messages, String text) {
        return messages.stream()
                .filter(m -> text.equals(m.getTextContent()))
                .findFirst()
                .orElse(null);
    }

    /** The event as a client receives it. */
    private static String json(AgentEvent event) {
        return JsonUtils.getJsonCodec().toJson(event);
    }

    // ==== Regression anchors for the audit-fix waves ====

    @Test
    @DisplayName(
            "fallback structured-output completion passes the gate; a retry re-forces the tool")
    void fallbackStructuredCompletionPassesTheGate() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () ->
                                        Flux.just(
                                                soToolResponse(
                                                        "so1",
                                                        Map.of(
                                                                "response",
                                                                Map.of(
                                                                        "location", "Paris",
                                                                        "temperature", "21C")))),
                                () ->
                                        Flux.just(
                                                soToolResponse(
                                                        "so2",
                                                        Map.of(
                                                                "response",
                                                                Map.of(
                                                                        "location", "Rome",
                                                                        "temperature", "25C"))))));
        GateRecorder gate =
                new GateRecorder(
                        input ->
                                input.retryCount() == 0
                                        ? FinalAnswerDecision.retry(reminder("Please fix it."))
                                        : FinalAnswerDecision.accept());
        ReActAgent agent = baseBuilder(model).middleware(gate).build();

        Msg result =
                agent.call(List.of(new UserMessage("hi")), WeatherResponse.class).block(TIMEOUT);

        assertNotNull(result);
        Map<?, ?> structured =
                (Map<?, ?>) result.getMetadata().get(MessageMetadataKeys.STRUCTURED_OUTPUT);
        assertNotNull(structured, "the typed contract must survive a gate retry");
        assertEquals("Rome", structured.get("location"));
        assertEquals("25C", structured.get("temperature"));
        assertEquals(2, gate.inputs.size(), "completion + retry-round consultations");
        assertEquals(List.of(0, 1), gate.retryCounts(), "the completion path consulted the gate");
        assertEquals(FinishReason.FINAL_ANSWER, gate.finishReasons().get(0));
    }

    @Test
    @DisplayName(
            "fallback structured output: the synthetic tool's arguments never reach the public"
                    + " stream ahead of the verdict")
    void fallbackStructuredToolIsInvisibleUnderAGate() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () ->
                                        Flux.just(
                                                soToolResponse(
                                                        "so1",
                                                        Map.of(
                                                                "response",
                                                                Map.of(
                                                                        "location",
                                                                        "Paris",
                                                                        "temperature",
                                                                        "21C")))),
                                () ->
                                        Flux.just(
                                                soToolResponse(
                                                        "so2",
                                                        Map.of(
                                                                "response",
                                                                Map.of(
                                                                        "location",
                                                                        "Rome",
                                                                        "temperature",
                                                                        "25C"))))));
        GateRecorder gate =
                new GateRecorder(
                        input ->
                                input.retryCount() == 0
                                        ? FinalAnswerDecision.retry(reminder("Please fix it."))
                                        : FinalAnswerDecision.accept());
        ReActAgent agent = baseBuilder(model).middleware(gate).build();

        List<AgentEvent> events =
                agent.streamEvents(
                                List.of(new UserMessage("hi")),
                                WeatherResponse.class,
                                RuntimeContext.empty())
                        .collectList()
                        .block(TIMEOUT);

        assertNotNull(events);
        List<AgentEvent> stream =
                events.stream().filter(e -> !(e instanceof AgentResultEvent)).toList();
        assertTrue(
                stream.stream().noneMatch(e -> json(e).contains("Paris")),
                "the rejected payload is nowhere on the public stream");
        assertEquals(
                List.of(TextBlockDeltaEvent.class),
                stream.stream()
                        .filter(e -> json(e).contains("Rome"))
                        .map(AgentEvent::getClass)
                        .toList(),
                "the certified payload arrives as the projection only");
        assertTrue(
                stream.stream().noneMatch(e -> json(e).contains("generate_response")),
                "the synthetic structured-output tool stays off the public stream");
        assertEquals(2, gate.inputs.size(), "completion and retry round were both consulted");
    }

    @Test
    @DisplayName(
            "fallback structured output: a replacement breaking the JSON contract fails closed")
    void fallbackStructuredInvalidReplacementFailsClosed() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () ->
                                        Flux.just(
                                                soToolResponse(
                                                        "so1",
                                                        Map.of(
                                                                "response",
                                                                Map.of(
                                                                        "location", "Paris",
                                                                        "temperature", "21C"))))));
        GateRecorder gate =
                new GateRecorder(
                        input -> FinalAnswerDecision.accept(assistantText("sanitized text")));
        ReActAgent agent = baseBuilder(model).middleware(gate).build();

        IllegalArgumentException error =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                agent.call(List.of(new UserMessage("hi")), WeatherResponse.class)
                                        .block(TIMEOUT),
                        "a plain-text replacement must not ship as the typed result");
        assertTrue(
                error.getMessage().contains("not valid JSON"),
                "the failure explains the broken contract: " + error.getMessage());
        assertEquals(1, model.callCount(), "no extra model round for a failed replacement");
    }

    @Test
    @DisplayName(
            "native structured output: a gate error fails the call without the fallback re-run")
    void nativeGateErrorFailsCallWithoutFallback() {
        NativeScriptedModel model =
                new NativeScriptedModel(
                        List.of(
                                () ->
                                        Flux.just(
                                                textResponse(
                                                        "{\"location\":\"Paris\",\"temperature\":"
                                                                + "\"21C\"}"))));
        GateRecorder gate =
                new GateRecorder(
                        input -> {
                            throw new IllegalStateException("checker down");
                        });
        ReActAgent agent = baseBuilder(model).middleware(gate).build();

        IllegalStateException error =
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                agent.call(List.of(new UserMessage("hi")), WeatherResponse.class)
                                        .block(TIMEOUT));
        assertEquals("checker down", error.getMessage());
        assertEquals(
                1,
                model.callCount(),
                "a gate verdict must never trigger the synthetic-tool fallback re-run");
    }

    @Test
    @DisplayName(
            "native structured output: a gate failure keeps the conversation, like the untyped"
                    + " path")
    void nativeGateFailureKeepsTheConversationState() {
        String answer = "{\"location\":\"Paris\",\"temperature\":\"21C\"}";
        List<Supplier<Flux<ChatResponse>>> scripts = new ArrayList<>();
        for (int i = 0; i < 11; i++) {
            scripts.add(() -> Flux.just(textResponse(answer)));
        }
        NativeScriptedModel model = new NativeScriptedModel(scripts);
        GateRecorder gate = new GateRecorder(input -> FinalAnswerDecision.retry(reminder("more")));
        ReActAgent agent = baseBuilder(model).middleware(gate).build();

        IllegalStateException error =
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                agent.call(List.of(new UserMessage("hi")), WeatherResponse.class)
                                        .block(TIMEOUT));
        assertTrue(error.getMessage().contains("retry limit"), error.getMessage());

        assertEquals(
                List.of("hi"),
                texts(agent.getAgentState().getContext()),
                "the caller's message stays; the retry transcript never entered the"
                        + " conversation");
        assertNull(
                agent.getAgentState().getFinalAnswerRetry(),
                "the failed call leaves nothing pending, as on the untyped path");
    }

    @Test
    @DisplayName("the fuse fails closed only after every gate of the tripping round was consulted")
    void fuseConsultsEveryGateOnTheTrippingRound() {
        GeneratorModel model = new GeneratorModel(messages -> Flux.just(textResponse("draft")));
        GateRecorder head = new GateRecorder(input -> FinalAnswerDecision.retry(reminder("head")));
        GateRecorder tail = new GateRecorder(input -> FinalAnswerDecision.retry(reminder("tail")));
        head.withOrder(2);
        ReActAgent agent = baseBuilder(model).middleware(head).middleware(tail).build();

        IllegalStateException error =
                assertThrows(
                        IllegalStateException.class,
                        () -> agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT));
        assertTrue(error.getMessage().contains("retry limit"), error.getMessage());
        assertEquals(11, head.inputs.size(), "every round consults the head gate");
        assertEquals(
                11,
                tail.inputs.size(),
                "the tripping round still consults the tail gate — vetoes never short-circuit");
    }

    @Test
    @DisplayName(
            "native structured output: wrap failure falls back through the gate, no early landing")
    void nativeWrapFailureFallsBackThroughTheGate() {
        NativeScriptedModel model =
                new NativeScriptedModel(
                        List.of(
                                () -> Flux.just(textResponse("not json")),
                                () ->
                                        Flux.just(
                                                soToolResponse(
                                                        "so1",
                                                        Map.of(
                                                                "response",
                                                                Map.of(
                                                                        "location", "Paris",
                                                                        "temperature", "21C"))))));
        GateRecorder gate = new GateRecorder(input -> FinalAnswerDecision.accept());
        ReActAgent agent = baseBuilder(model).middleware(gate).build();

        Msg result =
                agent.call(List.of(new UserMessage("hi")), WeatherResponse.class).block(TIMEOUT);

        assertNotNull(result, "the fallback re-run delivers a gated answer");
        assertEquals(2, gate.inputs.size(), "native attempt + fallback completion consultations");
        assertEquals(
                "not json",
                gate.inputs.get(0).candidate().getTextContent(),
                "the gate sees the raw native candidate before the wrap fails");
    }

    @Test
    @DisplayName("PostSummary rewrites BEFORE the verdict: the gate certifies the hook's summary")
    void postSummaryRewritePassesTheGate() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(toolUseResponse("t1", "search")),
                                () -> Flux.just(toolUseResponse("t2", "search")),
                                () -> Flux.just(textResponse("summary draft")),
                                () -> Flux.just(textResponse("summary draft 2"))));
        Hook rewriteHook =
                new Hook() {
                    @Override
                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                        if (event instanceof PostSummaryEvent post) {
                            post.setSummaryMessage(
                                    assistantText(
                                            "hooked: "
                                                    + post.getSummaryMessage().getTextContent()));
                        }
                        return Mono.just(event);
                    }
                };
        GateRecorder gate =
                new GateRecorder(
                        input ->
                                input.candidate().getTextContent().startsWith("hooked:")
                                        ? FinalAnswerDecision.retry(reminder("Please fix it."))
                                        : FinalAnswerDecision.accept());
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new LocalTool("search", false)))
                        .maxIters(2)
                        .middleware(gate)
                        .hook(rewriteHook)
                        .build();

        Msg result = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertNotNull(result);
        assertEquals(2, gate.inputs.size());
        assertTrue(
                gate.inputs.get(0).candidate().getTextContent().startsWith("hooked:"),
                "the gate's first candidate is the PostSummary rewrite, not the raw summary");
        assertEquals(FinishReason.MAX_ITERATIONS, gate.finishReasons().get(0));
        assertEquals("summary draft 2", result.getTextContent());
    }

    @Test
    @DisplayName("an interrupt issued while a gate deliberates is honored before anything ships")
    void interruptDuringConsultationIsHonoredBeforeDelivery() throws Exception {
        CountDownLatch consulted = new CountDownLatch(1);
        // The test releases the verdict, so the interrupt is sure to land mid-consultation.
        Sinks.One<FinalAnswerDecision> verdict = Sinks.one();
        MiddlewareBase deliberatingGate =
                new MiddlewareBase() {
                    @Override
                    public Mono<FinalAnswerDecision> onFinalAnswer(
                            RuntimeContext ctx, FinalAnswerInput input) {
                        consulted.countDown();
                        return verdict.asMono();
                    }
                };
        ScriptedModel model = new ScriptedModel(List.of(() -> Flux.just(textResponse("secret"))));
        ReActAgent agent = baseBuilder(model).middleware(deliberatingGate).build();

        RuntimeContext ctx = rc("u1", "s1");
        List<AgentEvent> events = new CopyOnWriteArrayList<>();
        AtomicReference<Throwable> terminal = new AtomicReference<>();
        CountDownLatch terminated = new CountDownLatch(1);
        agent.streamEvents(List.of(new UserMessage("hi")), ctx)
                .subscribe(
                        events::add,
                        error -> {
                            terminal.set(error);
                            terminated.countDown();
                        },
                        terminated::countDown);
        assertTrue(consulted.await(2, TimeUnit.SECONDS), "gate consulted");
        agent.interrupt(ctx);
        verdict.tryEmitValue(FinalAnswerDecision.accept());

        assertTrue(terminated.await(2, TimeUnit.SECONDS), "the interrupted stream terminates");
        assertEquals(
                0,
                liveAnswerContentEvents(events),
                "nothing ships: the interrupt beats the accept");
        Msg returned =
                events.stream()
                        .filter(AgentResultEvent.class::isInstance)
                        .map(e -> ((AgentResultEvent) e).getResult())
                        .findFirst()
                        .orElseThrow();
        assertEquals(
                GenerateReason.INTERRUPTED,
                returned.getGenerateReason(),
                "the call returns the interrupt recovery, never the candidate");
    }

    // ==== Coverage anchors (audit findings) ====

    @Test
    @DisplayName("cancelling mid-consultation leaks no answer content of any event type")
    void cancellationMidConsultationLeaksNothing() throws Exception {
        ScriptedModel model = new ScriptedModel(List.of(() -> Flux.just(textResponse("secret"))));
        ReActAgent agent =
                baseBuilder(model)
                        .middleware(
                                new MiddlewareBase() {
                                    @Override
                                    public Mono<FinalAnswerDecision> onFinalAnswer(
                                            RuntimeContext ctx, FinalAnswerInput input) {
                                        return Mono.never();
                                    }
                                })
                        .build();
        List<AgentEvent> events = new CopyOnWriteArrayList<>();
        CountDownLatch reviewing = new CountDownLatch(1);
        reactor.core.Disposable subscription =
                agent.streamEvents(List.of(new UserMessage("hi")))
                        .doOnNext(
                                e -> {
                                    events.add(e);
                                    if (e instanceof CustomEvent ce
                                            && "final_answer.reviewing".equals(ce.getName())) {
                                        reviewing.countDown();
                                    }
                                })
                        .subscribe();
        assertTrue(reviewing.await(2, TimeUnit.SECONDS), "consultation started");
        subscription.dispose();
        assertEquals(
                0,
                liveAnswerContentEvents(events),
                "dropped-not-buffered: zero Text/Thinking events of all six types after cancel");
    }

    @Test
    @DisplayName("maxIters exit over the stream: certified-only delivery with documented ordering")
    void maxItersExitCertifiedDeliveryOverStream() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(toolUseResponse("t1", "search")),
                                () -> Flux.just(toolUseResponse("t2", "search")),
                                () -> Flux.just(textResponse("summary draft"))));
        GateRecorder gate =
                new GateRecorder(input -> FinalAnswerDecision.accept(assistantText("fallback")));
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new LocalTool("search", false)))
                        .maxIters(2)
                        .middleware(gate)
                        .build();

        List<AgentEvent> events =
                agent.streamEvents(List.of(new UserMessage("hi"))).collectList().block(TIMEOUT);

        assertNotNull(events);
        assertEquals(List.of("fallback"), textDeltas(events), "certified replacement only");
        assertTrue(
                events.stream().noneMatch(e -> e.toString().contains("summary draft")),
                "the live summary never reaches the public stream");
        assertTrue(
                events.stream().anyMatch(e -> e instanceof ExceedMaxItersEvent),
                "max-iters marker still streams");
        int modelCallEnd = -1;
        int reviewing = -1;
        int firstTextStart = -1;
        for (int i = 0; i < events.size(); i++) {
            AgentEvent e = events.get(i);
            if (e instanceof ModelCallEndEvent && modelCallEnd < 0) modelCallEnd = i;
            if (e instanceof CustomEvent ce
                    && "final_answer.reviewing".equals(ce.getName())
                    && reviewing < 0) reviewing = i;
            if (e instanceof TextBlockStartEvent && firstTextStart < 0) firstTextStart = i;
        }
        assertTrue(modelCallEnd >= 0 && reviewing >= 0 && firstTextStart >= 0);
        assertTrue(
                modelCallEnd < reviewing && reviewing < firstTextStart,
                "ModelCallEnd → reviewing → certified text ordering");
    }

    @Test
    @DisplayName("rejected drafts reach the invocation journal and no public channel")
    void rejectedDraftReachesJournalOnly() {
        InMemoryThreadJournalStore store = new InMemoryThreadJournalStore();
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(textResponse("raw draft")),
                                () -> Flux.just(textResponse("clean"))));
        GateRecorder gate =
                new GateRecorder(
                        input ->
                                "raw draft".equals(input.candidate().getTextContent())
                                        ? FinalAnswerDecision.retry(reminder("Please fix it."))
                                        : FinalAnswerDecision.accept());
        ReActAgent agent = baseBuilder(model).middleware(gate).threadJournalStore(store).build();
        RuntimeContext ctx = rc("u1", "s1");

        Msg result = agent.call(List.of(new UserMessage("hi")), ctx).block(TIMEOUT);

        assertNotNull(result);
        assertEquals("clean", result.getTextContent());
        StringBuilder recorded = new StringBuilder();
        for (var event : agent.threadJournal(ctx).readAfter(0, 10_000)) {
            recorded.append(event.toString());
        }
        assertTrue(
                recorded.toString().contains("final_answer.rejected"),
                "the rejected original is audited to the invocation journal");
        assertTrue(
                recorded.toString().contains("raw draft"), "the audit carries the rejected text");
    }

    @Test
    @DisplayName("a decision carrying a message of the wrong role fails the call, audited")
    void wrongRoleDecisionFailsClosedAndIsAudited() {
        InMemoryThreadJournalStore store = new InMemoryThreadJournalStore();
        ScriptedModel model = new ScriptedModel(List.of(() -> Flux.just(textResponse("draft"))));
        // Built eagerly, so the factory throws inside the hook itself.
        MiddlewareBase systemReminder =
                new MiddlewareBase() {
                    @Override
                    public Mono<FinalAnswerDecision> onFinalAnswer(
                            RuntimeContext ctx, FinalAnswerInput input) {
                        return Mono.just(FinalAnswerDecision.retry(new SystemMessage("fix it")));
                    }
                };
        ReActAgent agent =
                baseBuilder(model).middleware(systemReminder).threadJournalStore(store).build();
        RuntimeContext ctx = rc("u1", "s1");

        IllegalArgumentException error =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> agent.call(List.of(new UserMessage("hi")), ctx).block(TIMEOUT));

        assertTrue(error.getMessage().contains("USER"), error.getMessage());
        assertTrue(
                agent.getAgentState().getContext().stream()
                        .noneMatch(m -> "draft".equals(m.getTextContent())),
                "nothing of the candidate is memorized");
        StringBuilder recorded = new StringBuilder();
        for (var event : agent.threadJournal(ctx).readAfter(0, 10_000)) {
            recorded.append(event.toString());
        }
        assertTrue(
                recorded.toString().contains("final_answer.rejected"),
                "the candidate the gate failed on is audited like a veto");
    }

    @Test
    @DisplayName("a declaration without the hook never activates the guard")
    void declarationWithoutTheHookNeverActivatesTheGuard() {
        ScriptedModel model = new ScriptedModel(List.of(() -> Flux.just(textResponse("plain"))));
        // Declares every point, as written before ON_FINAL_ANSWER existed; implements no gate.
        MiddlewareBase allOf =
                new MiddlewareBase() {
                    @Override
                    public Set<MiddlewareBase.ExtensionPoint> activePoints() {
                        return EnumSet.allOf(MiddlewareBase.ExtensionPoint.class);
                    }
                };
        ReActAgent agent = baseBuilder(model).middleware(allOf).build();

        List<AgentEvent> events =
                agent.streamEvents(List.of(new UserMessage("hi"))).collectList().block(TIMEOUT);

        assertNotNull(events);
        assertTrue(
                agent.middlewaresAt(MiddlewareBase.ExtensionPoint.ON_FINAL_ANSWER).isEmpty(),
                "a middleware that implements no gate is no gate");
        assertTrue(
                events.stream()
                        .noneMatch(
                                e ->
                                        e instanceof CustomEvent ce
                                                && ce.getName().startsWith("final_answer.")),
                "no gate events without an implemented gate");
        assertTrue(
                indexOf(events, TextBlockDeltaEvent.class)
                        < indexOf(events, ModelCallEndEvent.class),
                "the text streams live, ahead of the model call's end");
        assertEquals(List.of("plain"), textDeltas(events));
    }

    @Test
    @DisplayName("an implemented hook declared explicitly is a gate")
    void declaredHookActivatesTheGuard() {
        ScriptedModel model = new ScriptedModel(List.of(() -> Flux.just(textResponse("plain"))));
        MiddlewareBase gate =
                new MiddlewareBase() {
                    @Override
                    public Set<MiddlewareBase.ExtensionPoint> activePoints() {
                        return EnumSet.of(MiddlewareBase.ExtensionPoint.ON_FINAL_ANSWER);
                    }

                    @Override
                    public Mono<FinalAnswerDecision> onFinalAnswer(
                            RuntimeContext ctx, FinalAnswerInput input) {
                        return Mono.just(FinalAnswerDecision.accept());
                    }
                };
        ReActAgent agent = baseBuilder(model).middleware(gate).build();

        List<AgentEvent> events =
                agent.streamEvents(List.of(new UserMessage("hi"))).collectList().block(TIMEOUT);

        assertNotNull(events);
        assertTrue(
                events.stream()
                        .anyMatch(
                                e ->
                                        e instanceof CustomEvent ce
                                                && "final_answer.reviewing".equals(ce.getName())),
                "the declaration lights the guard once the hook is behind it");
        assertEquals(List.of("plain"), textDeltas(events), "accept delivers as-is");
    }

    @Test
    @DisplayName("a middleware hooking another point never activates the guard")
    void otherHookMiddlewareDoesNotActivateGuard() {
        ScriptedModel model = new ScriptedModel(List.of(() -> Flux.just(textResponse("plain"))));
        MiddlewareBase onAgentOnly =
                new MiddlewareBase() {
                    @Override
                    public Set<MiddlewareBase.ExtensionPoint> activePoints() {
                        return EnumSet.of(MiddlewareBase.ExtensionPoint.ON_AGENT);
                    }

                    @Override
                    public Flux<AgentEvent> onAgent(
                            io.agentscope.core.agent.Agent a,
                            RuntimeContext c,
                            AgentInput in,
                            Function<AgentInput, Flux<AgentEvent>> next) {
                        return next.apply(in);
                    }
                };
        ReActAgent agent = baseBuilder(model).middleware(onAgentOnly).build();

        List<AgentEvent> events =
                agent.streamEvents(List.of(new UserMessage("hi"))).collectList().block(TIMEOUT);

        assertNotNull(events);
        assertTrue(
                events.stream()
                        .noneMatch(
                                e ->
                                        e instanceof CustomEvent ce
                                                && ce.getName().startsWith("final_answer.")),
                "no gate events from an ordinary middleware");
        assertEquals(List.of("plain"), textDeltas(events), "live streaming intact");
    }

    @Test
    @DisplayName("a gate error at the returnDirect exit fails the call")
    void gateErrorAtReturnDirectExitFailsCall() {
        ScriptedModel model =
                new ScriptedModel(List.of(() -> Flux.just(toolUseResponse("t1", "direct"))));
        MiddlewareBase bomb =
                new MiddlewareBase() {
                    @Override
                    public Mono<FinalAnswerDecision> onFinalAnswer(
                            RuntimeContext ctx, FinalAnswerInput input) {
                        return Mono.error(new IllegalStateException("gate down"));
                    }
                };
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new LocalTool("direct", true)))
                        .middleware(bomb)
                        .build();

        assertThrows(
                IllegalStateException.class,
                () -> agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT),
                "fail closed at the returnDirect exit too");
    }

    @Test
    @DisplayName(
            "native structured output: a gate error at the returnDirect exit fails the call"
                    + " without the fallback re-run")
    void nativeGateErrorAtReturnDirectExitFailsWithoutFallback() {
        NativeScriptedModel model =
                new NativeScriptedModel(List.of(() -> Flux.just(toolUseResponse("t1", "direct"))));
        MiddlewareBase bomb =
                new MiddlewareBase() {
                    @Override
                    public Mono<FinalAnswerDecision> onFinalAnswer(
                            RuntimeContext ctx, FinalAnswerInput input) {
                        return Mono.error(new IllegalStateException("gate down"));
                    }
                };
        ReActAgent agent =
                baseBuilder(model)
                        .toolkit(toolkitWith(new LocalTool("direct", true)))
                        .middleware(bomb)
                        .build();

        IllegalStateException error =
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                agent.call(List.of(new UserMessage("hi")), WeatherResponse.class)
                                        .block(TIMEOUT));

        assertEquals("gate down", error.getMessage());
        assertEquals(
                1,
                model.callCount(),
                "a gate verdict must never trigger the synthetic-tool fallback re-run");
        List<Msg> context = agent.getAgentState().getContext();
        assertEquals("hi", context.get(0).getTextContent(), "the conversation is kept");
        assertTrue(
                context.stream().noneMatch(m -> "tool-output".equals(m.getTextContent())),
                "the candidate the gate failed on is not memorized");
    }

    @Test
    @DisplayName("reviewing fires once per consultation, retry re-entry rounds included")
    void reviewingFiresOncePerConsultationIncludingRetryRounds() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(textResponse("draft")),
                                () -> Flux.just(textResponse("good"))));
        GateRecorder gate =
                new GateRecorder(
                        input ->
                                "draft".equals(input.candidate().getTextContent())
                                        ? FinalAnswerDecision.retry(reminder("Please fix it."))
                                        : FinalAnswerDecision.accept());
        ReActAgent agent = baseBuilder(model).middleware(gate).build();

        List<AgentEvent> events =
                agent.streamEvents(List.of(new UserMessage("hi"))).collectList().block(TIMEOUT);

        assertNotNull(events);
        long reviewing =
                events.stream()
                        .filter(
                                e ->
                                        e instanceof CustomEvent ce
                                                && "final_answer.reviewing".equals(ce.getName()))
                        .count();
        assertEquals(2, reviewing, "once per consultation round, reject re-entry included");
    }

    @Test
    @DisplayName("gates with equal order() keep registration order")
    void sameOrderGatesKeepRegistrationOrder() {
        ScriptedModel model = new ScriptedModel(List.of(() -> Flux.just(textResponse("draft"))));
        GateRecorder head =
                new GateRecorder(input -> FinalAnswerDecision.accept(assistantText("A-out")));
        GateRecorder tail = new GateRecorder(input -> FinalAnswerDecision.accept());
        ReActAgent agent = baseBuilder(model).middleware(head).middleware(tail).build();

        agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertEquals(
                "A-out",
                tail.inputs.get(0).candidate().getTextContent(),
                "the earlier-registered gate ran first and fed its replacement forward");
    }

    @Test
    @DisplayName("the 10th retry is still honored before the fuse trips")
    void tenthRetryStillHonoredThenAccepts() {
        List<Supplier<Flux<ChatResponse>>> scripts = new ArrayList<>();
        for (int i = 0; i < 11; i++) {
            scripts.add(() -> Flux.just(textResponse("draft")));
        }
        ScriptedModel model = new ScriptedModel(scripts);
        GateRecorder gate = GateRecorder.rejecting("draft", 10);
        ReActAgent agent = baseBuilder(model).middleware(gate).build();

        Msg result = agent.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertNotNull(result, "the limit is exactly 10 — the 11th consultation accepts");
        assertEquals(11, gate.inputs.size(), "11 consultations, retryCount 0..10");
        assertEquals(11, model.callCount());
    }

    @Test
    @DisplayName("an accepting gate delivers exactly what a gateless agent delivers (parity)")
    void acceptingGateMatchesGatelessDelivery() {
        ScriptedModel gatelessModel =
                new ScriptedModel(List.of(() -> Flux.just(textResponse("clean answer"))));
        ReActAgent gateless = baseBuilder(gatelessModel).build();
        ScriptedModel gatedModel =
                new ScriptedModel(List.of(() -> Flux.just(textResponse("clean answer"))));
        GateRecorder gate = new GateRecorder(input -> FinalAnswerDecision.accept());
        ReActAgent gated = baseBuilder(gatedModel).middleware(gate).build();

        List<AgentEvent> gatelessEvents =
                gateless.streamEvents(List.of(new UserMessage("hi"))).collectList().block(TIMEOUT);
        Msg gatelessResult = gateless.call(List.of(new UserMessage("hi"))).block(TIMEOUT);
        List<AgentEvent> gatedEvents =
                gated.streamEvents(List.of(new UserMessage("hi"))).collectList().block(TIMEOUT);
        Msg gatedResult = gated.call(List.of(new UserMessage("hi"))).block(TIMEOUT);

        assertNotNull(gatelessResult);
        assertNotNull(gatedResult);
        assertEquals(textDeltas(gatelessEvents), textDeltas(gatedEvents));
        assertEquals(gatelessResult.getTextContent(), gatedResult.getTextContent());
        assertEquals(
                gateless.getAgentState().getContext().stream()
                        .filter(m -> m instanceof AssistantMessage)
                        .reduce((first, second) -> second)
                        .map(Msg::getTextContent)
                        .orElse(null),
                gated.getAgentState().getContext().stream()
                        .filter(m -> m instanceof AssistantMessage)
                        .reduce((first, second) -> second)
                        .map(Msg::getTextContent)
                        .orElse(null),
                "memory tails agree: certified delivery with an accepting gate is live delivery");
    }

    /** Tool-use response calling the fallback structured-output tool with arbitrary input. */
    private static ChatResponse soToolResponse(String toolId, Map<String, Object> input) {
        return ChatResponse.builder()
                .content(
                        List.of(
                                ToolUseBlock.builder()
                                        .id(toolId)
                                        .name("generate_response")
                                        .input(input)
                                        .content(JsonUtils.getJsonCodec().toJson(input))
                                        .build()))
                .usage(new ChatUsage(10, 5, 1.0))
                .build();
    }

    /** Counts all six live answer-content event types (Text/Thinking × Start/Delta/End). */
    private static long liveAnswerContentEvents(List<AgentEvent> events) {
        return events.stream()
                .filter(
                        e ->
                                e instanceof TextBlockStartEvent
                                        || e instanceof TextBlockDeltaEvent
                                        || e instanceof TextBlockEndEvent
                                        || e instanceof ThinkingBlockStartEvent
                                        || e instanceof ThinkingBlockDeltaEvent
                                        || e instanceof ThinkingBlockEndEvent)
                .count();
    }

    /** Scripted model that advertises native structured-output support. */
    private static final class NativeScriptedModel extends ChatModelBase {
        private final List<Supplier<Flux<ChatResponse>>> scripts;
        private final AtomicInteger idx = new AtomicInteger();

        NativeScriptedModel(List<Supplier<Flux<ChatResponse>>> scripts) {
            this.scripts = scripts;
        }

        @Override
        public String getModelName() {
            return "native-scripted";
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            int i = idx.getAndIncrement();
            return i >= scripts.size()
                    ? Flux.just(textResponse("unexpected"))
                    : scripts.get(i).get();
        }

        @Override
        public boolean supportsNativeStructuredOutput() {
            return true;
        }

        int callCount() {
            return idx.get();
        }
    }

    static class WeatherResponse {
        public String location;
        public String temperature;
        public String condition;
    }
}
