/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.test.MockModel;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.core.hook.PostReasoningEvent;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.journal.ModelInvocation;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultMessage;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.FinalAnswerDecision;
import io.agentscope.core.middleware.FinalAnswerInput;
import io.agentscope.core.middleware.FinishReason;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.JsonFileAgentStateStore;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.util.JsonUtils;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class ReActAgentStructuredOutputGraceTest {
    private static final GenerateOptions NO_TOOLS =
            GenerateOptions.builder().toolChoice(new ToolChoice.None()).build();
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final List<Msg> INPUT = List.of(new UserMessage("Find it"));

    static class Answer {
        public String value;
    }

    static class Business {
        final AtomicInteger calls = new AtomicInteger();

        @Tool(description = "Find the answer")
        public String lookup() {
            calls.incrementAndGet();
            return "ok";
        }
    }

    private static ChatResponse tool(String id, String name, Map<String, Object> args) {
        return ChatResponse.builder()
                .content(
                        List.of(
                                ToolUseBlock.builder()
                                        .name(name)
                                        .id(id)
                                        .input(args)
                                        .content(JsonUtils.getJsonCodec().toJson(args))
                                        .build()))
                .build();
    }

    private static ChatResponse text(String value) {
        return ChatResponse.builder()
                .content(List.of(TextBlock.builder().text(value).build()))
                .build();
    }

    private static final class Script implements Model {
        final List<Boolean> reminded = new CopyOnWriteArrayList<>();
        boolean specific = true;
        final List<List<String>> schemas = new CopyOnWriteArrayList<>();
        final List<Boolean> disabled = new CopyOnWriteArrayList<>();
        final List<Boolean> forced = new CopyOnWriteArrayList<>();
        private final List<String> steps;

        Script(String... steps) {
            this.steps = List.of(steps);
        }

        @Override
        public String getModelName() {
            return "grace-fixture";
        }

        @Override
        public boolean supportsToolChoiceSpecific() {
            return specific;
        }

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            int i = schemas.size();
            schemas.add(
                    tools == null ? List.of() : tools.stream().map(ToolSchema::getName).toList());
            disabled.add(options != null && options.getToolChoice() instanceof ToolChoice.None);
            forced.add(
                    options != null
                            && options.getToolChoice() instanceof ToolChoice.Specific choice
                            && choice.toolName().equals("generate_response"));
            reminded.add(
                    messages.stream()
                            .flatMap(m -> m.getContentBlocks(TextBlock.class).stream())
                            .anyMatch(
                                    t ->
                                            t.getText().contains("You MUST call")
                                                    && t.getText().contains("generate_response")));
            if (schemas.get(i).isEmpty()) {
                return Flux.just(text("summary"));
            }
            return Flux.just(
                    switch (steps.get(i)) {
                        case "fail" -> throw new IllegalStateException("primary unavailable");
                        case "lookup" -> tool("id" + i, "lookup", Map.of());
                        case "invalid" ->
                                tool(
                                        "id" + i,
                                        "generate_response",
                                        Map.of("response", "not an object"));
                        case "answer" ->
                                tool(
                                        "response" + i,
                                        "generate_response",
                                        Map.of("response", Map.of("value", "ok")));
                        default -> text("prose");
                    });
        }
    }

    private final Business business = new Business();

    private ReActAgent.Builder builder(Script model) {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(business);
        return ReActAgent.builder().name("test").model(model).toolkit(toolkit).maxIters(1);
    }

    @Test
    void recoversAfterTheLastBusinessTool() {
        Script model = new Script("lookup", "answer");
        Msg output;
        try (var agent = builder(model).build()) {
            output = agent.call(new UserMessage("Find it"), Answer.class).block(TIMEOUT);
        }
        assertTrue(output.hasStructuredData());
        assertEquals("ok", output.getStructuredData(Answer.class).value);
        assertEquals(List.of(false, true), model.forced);
        assertEquals(List.of("generate_response"), model.schemas.get(1));
        assertEquals(1, business.calls.get());
    }

    private Msg call(ReActAgent.Builder builder) {
        try (ReActAgent agent = builder.build()) {
            return agent.call(INPUT, Answer.class).block(TIMEOUT);
        }
    }

    @Test
    void builderCopiesAndValidation() {
        var builder = builder(new Script()).structuredOutputGraceIters(2);
        try (ReActAgent agent = builder.copy().build();
                ReActAgent copy = ReActAgent.Builder.fromAgent(agent).build()) {
            assertEquals(2, agent.getReactConfig().structuredOutputGraceIters());
            assertEquals(2, copy.getReactConfig().structuredOutputGraceIters());
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> builder.structuredOutputGraceIters(0).build());
    }

    @Test
    void streamingSchemaRetriesInvalidArgumentsWithTheSameReminderWithoutToolChoice() {
        Script model = new Script("lookup", "invalid", "answer");
        model.specific = false;
        JsonNode schema =
                JsonUtils.getJsonCodec()
                        .fromJson(
                                "{\"type\":\"object\",\"properties\":{\"value\":{\"type\":\"string\"}},\"required\":[\"value\"]}",
                                JsonNode.class);
        try (ReActAgent agent = builder(model).structuredOutputGraceIters(2).build()) {
            Msg output =
                    agent.streamEvents(INPUT, schema, RuntimeContext.empty())
                            .ofType(AgentResultEvent.class)
                            .map(AgentResultEvent::getResult)
                            .single()
                            .block(TIMEOUT);
            assertEquals("ok", output.getStructuredData(Answer.class).value);
            assertEquals(List.of(false, false, false), model.forced);
            assertEquals(List.of(true, true, true), model.reminded);
            assertEquals(1, business.calls.get());
        }
    }

    @Test
    void proseOnTheLastNormalRoundDoesNotDoubleCharge() {
        Script model = new Script("prose", "answer");
        assertTrue(call(builder(model).structuredOutputGraceIters(1)).hasStructuredData());
        assertEquals(List.of(false, true), model.forced);
    }

    @Test
    void earlyProseRetriesSpendTheSameBudget() {
        Script model = new Script("prose", "lookup");
        Msg result = call(builder(model).maxIters(2).structuredOutputGraceIters(1));
        assertEquals(GenerateReason.MAX_ITERATIONS, result.getGenerateReason());
        assertEquals(List.of(false, true, false), model.forced);
        assertEquals(List.of(), model.schemas.get(2));
        assertEquals(1, business.calls.get());
    }

    @Test
    void earlyForceOnlyAppliesToTheNextRequest() {
        Script model = new Script("prose", "lookup", "lookup", "answer");
        assertTrue(
                call(builder(model).maxIters(3).structuredOutputGraceIters(2)).hasStructuredData());
        assertEquals(List.of(false, true, false, true), model.forced);
        assertEquals(2, business.calls.get());
    }

    @Test
    void explicitChoiceCannotLeakIntoTheToolFreeSummary() {
        Script model = new Script("lookup", "prose");
        Msg result =
                call(
                        builder(model)
                                .structuredOutputGraceIters(1)
                                .generateOptions(
                                        GenerateOptions.builder()
                                                .toolChoice(
                                                        new ToolChoice.Specific(
                                                                "generate_response"))
                                                .build()));
        assertEquals(GenerateReason.MAX_ITERATIONS, result.getGenerateReason());
        assertEquals(List.of(true, true, false), model.forced);
        assertEquals(List.of(), model.schemas.get(2));
    }

    @Test
    void fiveDefaultRecoveryRoundsThenOneToolFreeSummaryEvenOnLastProse() {
        Script model = new Script("lookup", "prose", "prose", "prose", "prose", "prose");
        Msg result = call(builder(model));
        assertEquals(GenerateReason.MAX_ITERATIONS, result.getGenerateReason());
        assertFalse(result.hasStructuredData());
        assertEquals(List.of(false, true, true, true, true, true, false), model.forced);
        assertEquals(List.of(), model.schemas.get(6));
        assertFalse(model.reminded.get(6));
    }

    @Test
    void hallucinatedBusinessToolsArePairedButNotDispatchedInGrace() {
        Script model = new Script("lookup", "lookup", "lookup");
        try (ReActAgent agent = builder(model).structuredOutputGraceIters(2).build()) {
            Msg result = agent.call(INPUT, Answer.class).block(TIMEOUT);
            assertEquals(GenerateReason.MAX_ITERATIONS, result.getGenerateReason());
            assertEquals(1, business.calls.get());
            assertEquals(List.of(false, true, true, false), model.forced);
            assertEquals(
                    List.of("id1", "id2"),
                    agent.getAgentState().getContext().stream()
                            .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                            .filter(t -> t.getState() == ToolResultState.ERROR)
                            .map(ToolResultBlock::getId)
                            .toList());
        }
    }

    @ParameterizedTest
    @CsvSource({"3,0,false,2", "3,1,false,1", "4,0,false,1", "2147483647,0,false,1"})
    void restoredPositionDoesNotRestartTheBudget(int iter, int early, boolean pending, int count) {
        Script model = new Script("prose");
        var ctx =
                RuntimeContext.builder()
                        .put(
                                AgentExecutionPosition.class,
                                new AgentExecutionPosition(iter, iter - 1, early, pending))
                        .build();
        try (ReActAgent agent = builder(model).structuredOutputGraceIters(3).build()) {
            Msg result = agent.call(INPUT, Answer.class, ctx).block(TIMEOUT);
            assertEquals(GenerateReason.MAX_ITERATIONS, result.getGenerateReason());
            assertEquals(count, model.schemas.size());
            assertEquals(List.of(), model.schemas.get(count - 1));
        }
    }

    @Test
    void journalRestoresTheForcedRetryWithoutAnExplicitExecutionPosition() {
        var journal = new InMemoryThreadJournalStore();
        Script interrupted = new Script("prose", "fail");
        try (var first =
                builder(interrupted)
                        .threadJournalStore(journal)
                        .journalAgentId("retry")
                        .maxIters(2)
                        .structuredOutputGraceIters(1)
                        .build()) {
            var ctx = RuntimeContext.builder().userId("u").sessionId("s").build();
            var failure =
                    assertThrows(
                            IllegalStateException.class,
                            () -> first.call(INPUT, Answer.class, ctx).block(TIMEOUT));
            assertEquals("primary unavailable", failure.getMessage());
            assertEquals(List.of(false, true), interrupted.forced);
        }

        Script model = new Script("lookup", "answer");
        try (var resumed =
                builder(model)
                        .threadJournalStore(journal)
                        .journalAgentId("retry")
                        .maxIters(2)
                        .structuredOutputGraceIters(1)
                        .build()) {
            var ctx = RuntimeContext.builder().userId("u").sessionId("s").build();
            Msg result = resumed.call(List.<Msg>of(), Answer.class, ctx).block(TIMEOUT);
            assertEquals(List.of(true, false), model.forced);
            assertEquals(GenerateReason.MAX_ITERATIONS, result.getGenerateReason());
        }
    }

    @Test
    void pendingEarlyRetryIsForcedAfterResumeAndNotChargedAgain() {
        Script model = new Script("lookup", "answer");
        var ctx =
                RuntimeContext.builder()
                        .put(
                                AgentExecutionPosition.class,
                                new AgentExecutionPosition(1, 0, 1, true))
                        .build();
        try (ReActAgent agent = builder(model).maxIters(2).structuredOutputGraceIters(2).build()) {
            Msg result = agent.call(INPUT, Answer.class, ctx).block(TIMEOUT);
            assertTrue(result.hasStructuredData());
            assertEquals(List.of(true, true), model.forced);
        }
    }

    @Test
    void pendingToolConsumesTheForcedRetryBeforeActingResumes() {
        Script model = new Script("prose", "lookup", "answer");
        var ctx =
                RuntimeContext.builder()
                        .put(
                                AgentExecutionPosition.class,
                                new AgentExecutionPosition(1, 0, 1, true))
                        .build();
        try (ReActAgent agent = builder(model).maxIters(3).hook(stopReply(model, 2)).build()) {
            assertEquals(
                    GenerateReason.REASONING_STOP_REQUESTED,
                    agent.call(INPUT, Answer.class).block(TIMEOUT).getGenerateReason());
            Msg result = agent.call(List.of(), Answer.class, ctx).block(TIMEOUT);
            assertTrue(result.hasStructuredData());
            assertEquals(List.of(false, true, false), model.forced);
        }
    }

    @Test
    void largestPositiveGraceDoesNotOverflowTheLimit() {
        Script model = new Script("lookup", "answer");
        assertTrue(
                call(builder(model).structuredOutputGraceIters(Integer.MAX_VALUE))
                        .hasStructuredData());
        assertEquals(List.of(false, true), model.forced);
    }

    private static MiddlewareBase replaceTools(GenerateOptions options) {
        var lookup = ToolSchema.builder().name("lookup").description("lookup").build();
        return new MiddlewareBase() {
            @Override
            public Flux<AgentEvent> onModelCall(
                    Agent agent,
                    RuntimeContext context,
                    ModelCallInput input,
                    Function<ModelCallInput, Flux<AgentEvent>> next) {
                return next.apply(
                        new ModelCallInput(
                                input.messages(), List.of(lookup), options, input.model()));
            }
        };
    }

    @Test
    void modelCallMiddlewareCannotDropTheGraceChoiceOrReintroduceBusinessTools() {
        Script model = new Script("lookup", "answer");
        var replaceRequest = replaceTools(GenerateOptions.builder().build());
        assertTrue(call(builder(model).middleware(replaceRequest)).hasStructuredData());
        assertEquals(List.of(false, true), model.forced);
        assertEquals(List.of("generate_response"), model.schemas.get(1));
    }

    @ParameterizedTest
    @CsvSource({"1,true", "1,false", "3,true", "3,false"})
    void recoveryHonorsTheModelSelectedByMiddleware(int limit, boolean supportsSpecific) {
        Script original = new Script(limit == 1 ? "lookup" : "prose");
        original.specific = !supportsSpecific;
        Script routed = new Script("answer");
        routed.specific = supportsSpecific;
        var router =
                new MiddlewareBase() {
                    @Override
                    public Flux<AgentEvent> onModelCall(
                            Agent agent,
                            RuntimeContext context,
                            ModelCallInput input,
                            Function<ModelCallInput, Flux<AgentEvent>> next) {
                        if (original.schemas.isEmpty()) return next.apply(input);
                        return next.apply(
                                new ModelCallInput(
                                        input.messages(), input.tools(), input.options(), routed));
                    }
                };
        assertTrue(call(builder(original).maxIters(limit).middleware(router)).hasStructuredData());
        assertEquals(
                List.of(
                        limit == 1
                                ? List.of("generate_response")
                                : List.of("lookup", "generate_response")),
                routed.schemas);
        assertEquals(List.of(true), routed.reminded);
        assertEquals(List.of(supportsSpecific), routed.forced);
        assertEquals(limit == 1 ? 1 : 0, business.calls.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void recordedRecoveryUsesTheResumedModelCapability(boolean supportsSpecific) {
        Script main = new Script("prose");
        main.specific = !supportsSpecific;
        Script backup = new Script("answer");
        backup.specific = supportsSpecific;
        var host =
                new ModelInvocation() {
                    @Override
                    public boolean resumingFallback(String purpose) {
                        return purpose.equals("REASONING") && !main.schemas.isEmpty();
                    }

                    @Override
                    public Flux<ChatResponse> stream(
                            String name,
                            String purpose,
                            List<Msg> messages,
                            List<ToolSchema> tools,
                            GenerateOptions opts,
                            Function<String, Flux<ChatResponse>> next) {
                        return next.apply(UUID.randomUUID().toString());
                    }
                };
        var ctx = RuntimeContext.builder().put(ModelInvocation.class, host).build();
        try (var agent =
                builder(main)
                        .fallbackModel(backup)
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .build()) {
            assertTrue(agent.call(INPUT, Answer.class, ctx).block(TIMEOUT).hasStructuredData());
            assertEquals(List.of(supportsSpecific), backup.forced);
            assertEquals(List.of(true), backup.reminded);
        }
    }

    @Test
    void aFallbackWithoutNamedToolSupportReceivesOnlyTheReminder() {
        Script primary = new Script("lookup", "fail");
        Script fallback = new Script("answer");
        fallback.specific = false;
        assertTrue(call(builder(primary).fallbackModel(fallback)).hasStructuredData());
        assertEquals(List.of(false, true), primary.forced);
        assertEquals(List.of(List.of("generate_response")), fallback.schemas);
        assertEquals(List.of(true), fallback.reminded);
        assertEquals(List.of(false), fallback.forced);
        assertEquals(1, business.calls.get());
    }

    @Test
    void aSummaryStaysToolFreeEvenIfMiddlewareRebuildsTheRequest() {
        Script model = new Script("lookup", "prose", "prose");
        var inject =
                replaceTools(
                        GenerateOptions.builder()
                                .toolChoice(new ToolChoice.Specific("generate_response"))
                                .build());
        Msg output = call(builder(model).structuredOutputGraceIters(1).middleware(inject));
        assertEquals(GenerateReason.MAX_ITERATIONS, output.getGenerateReason());
        assertEquals(List.of(), model.schemas.get(2));
        assertEquals(List.of(true, true, false), model.forced);
        assertEquals(1, business.calls.get());
    }

    private static MiddlewareBase retryFirstAnswer(List<FinishReason> reasons) {
        return new MiddlewareBase() {
            @Override
            public Mono<FinalAnswerDecision> onFinalAnswer(
                    RuntimeContext ctx, FinalAnswerInput input) {
                reasons.add(input.finishReason());
                return Mono.just(
                        input.retryCount() == 0
                                ? FinalAnswerDecision.retry(new UserMessage("Try again"))
                                : FinalAnswerDecision.accept());
            }
        };
    }

    @Test
    void aVetoOfTheLargestRestoredPositionCannotReopenBusinessTools() {
        Script model = new Script();
        var ctx =
                RuntimeContext.builder()
                        .put(
                                AgentExecutionPosition.class,
                                new AgentExecutionPosition(
                                        Integer.MAX_VALUE, Integer.MAX_VALUE - 1))
                        .build();
        var gate = retryFirstAnswer(new CopyOnWriteArrayList<>());
        try (ReActAgent agent = builder(model).middleware(gate).build()) {
            Msg result = agent.call(INPUT, Answer.class, ctx).block(TIMEOUT);
            assertEquals(GenerateReason.MAX_ITERATIONS, result.getGenerateReason());
            assertEquals(List.of(List.of(), List.of()), model.schemas);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"answer", "prose"})
    void gateVetoCannotReopenExhaustedGrace(String lastAttempt) {
        Script model = new Script("lookup", lastAttempt, "prose", "answer");
        List<FinishReason> reasons = new CopyOnWriteArrayList<>();
        var gate = retryFirstAnswer(reasons);
        Msg output = call(builder(model).structuredOutputGraceIters(1).middleware(gate));
        assertEquals(GenerateReason.MAX_ITERATIONS, output.getGenerateReason());
        assertFalse(output.hasStructuredData());
        boolean vetoedSummary = lastAttempt.equals("prose");
        assertEquals(
                List.of(
                        vetoedSummary ? FinishReason.MAX_ITERATIONS : FinishReason.FINAL_ANSWER,
                        FinishReason.MAX_ITERATIONS),
                reasons);
        assertEquals(
                vetoedSummary ? List.of(false, true, false, false) : List.of(false, true, false),
                model.forced);
        for (var tools : model.schemas.subList(2, model.schemas.size()))
            assertTrue(tools.isEmpty());
    }

    @Test
    @SuppressWarnings("removal")
    void hookCannotKeepRestartingGrace() {
        Script model = new Script("prose", "prose");
        Hook hook =
                new Hook() {
                    @Override
                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                        if (event instanceof PostReasoningEvent post) post.gotoReasoning();
                        return Mono.just(event);
                    }
                };
        Msg output = call(builder(model).structuredOutputGraceIters(1).hook(hook));
        assertEquals(GenerateReason.MAX_ITERATIONS, output.getGenerateReason());
        assertEquals(List.of(false, true, false), model.forced);
    }

    @Test
    void ordinaryAndNativeCallsDoNotEnterGrace() {
        Script plain = new Script("lookup");
        try (ReActAgent agent = builder(plain).build()) {
            assertEquals(
                    GenerateReason.MAX_ITERATIONS,
                    agent.call(INPUT).block(TIMEOUT).getGenerateReason());
            assertEquals(List.of(List.of("lookup"), List.of()), plain.schemas);
        }
        MockModel nativeModel =
                new MockModel("{\"value\":\"native\"}") {
                    @Override
                    public boolean supportsNativeStructuredOutput() {
                        return true;
                    }
                };
        try (ReActAgent agent =
                ReActAgent.builder().name("native").model(nativeModel).maxIters(1).build()) {
            Msg output = agent.call(INPUT, Answer.class).block(TIMEOUT);
            assertEquals("native", output.getStructuredData(Answer.class).value);
            assertEquals(1, nativeModel.getCallCount());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void resumeKeepsGraceRestrictionsAndBudget(int grace) {
        Script model = new Script("lookup", "lookup", "answer");
        try (ReActAgent agent =
                builder(model)
                        .structuredOutputGraceIters(grace)
                        .hook(stopReply(model, 2))
                        .build()) {
            assertEquals(
                    GenerateReason.REASONING_STOP_REQUESTED,
                    agent.call(INPUT, Answer.class).block(TIMEOUT).getGenerateReason());
            Msg result = agent.call(List.<Msg>of(), Answer.class).block(TIMEOUT);
            assertEquals(1, business.calls.get());
            assertEquals(grace == 2, result.hasStructuredData());
            assertEquals(
                    grace == 1 ? List.of() : List.of("generate_response"), model.schemas.get(2));
        }
    }

    @Test
    void restrictedCallsStayRestrictedAfterReload(@TempDir Path directory) {
        Script model = new Script("lookup", "lookup", "answer");
        RuntimeContext context = RuntimeContext.builder().userId("u").sessionId("resume").build();
        try (ReActAgent agent =
                builder(model)
                        .structuredOutputGraceIters(2)
                        .stateStore(new JsonFileAgentStateStore(directory))
                        .hook(stopReply(model, 2))
                        .build()) {
            assertEquals(
                    GenerateReason.REASONING_STOP_REQUESTED,
                    agent.call(INPUT, Answer.class, context).block(TIMEOUT).getGenerateReason());
        }
        try (ReActAgent resumed =
                builder(model)
                        .structuredOutputGraceIters(2)
                        .stateStore(new JsonFileAgentStateStore(directory))
                        .build()) {
            Msg output =
                    resumed.call(
                                    List.of(),
                                    Answer.class,
                                    RuntimeContext.builder()
                                            .userId("u")
                                            .sessionId("resume")
                                            .build())
                            .block(TIMEOUT);
            assertEquals(1, business.calls.get());
            assertEquals("ok", output.getStructuredData(Answer.class).value);
            assertEquals(List.of("generate_response"), model.schemas.get(2));
        }
    }

    @Test
    void ordinaryOrphanRecoveryKeepsTheExistingIterationLimit() {
        Script model = new Script("lookup", "lookup");
        try (var agent =
                builder(model)
                        .maxIters(1)
                        .enablePendingToolRecovery(true)
                        .hook(stopReply(model, 1))
                        .build()) {
            assertEquals(
                    GenerateReason.REASONING_STOP_REQUESTED,
                    agent.call(INPUT).block(TIMEOUT).getGenerateReason());
            Msg result = agent.call(new UserMessage("Another question")).block(TIMEOUT);
            assertEquals(GenerateReason.MAX_ITERATIONS, result.getGenerateReason());
            assertEquals(0, business.calls.get());
            assertEquals(List.of(List.of("lookup"), List.of()), model.schemas);
        }
    }

    @Test
    void structuredTurnAfterAnOrdinaryOrphanGetsItsFullBudget() {
        Script model = new Script("lookup", "lookup", "answer");
        try (var agent =
                builder(model)
                        .maxIters(1)
                        .enablePendingToolRecovery(true)
                        .hook(stopReply(model, 1))
                        .build()) {
            assertEquals(
                    GenerateReason.REASONING_STOP_REQUESTED,
                    agent.call(INPUT).block(TIMEOUT).getGenerateReason());
            Msg result =
                    agent.call(new UserMessage("Another question"), Answer.class).block(TIMEOUT);
            assertTrue(result.hasStructuredData());
            assertEquals(1, business.calls.get());
            assertEquals(List.of(false, false, true), model.forced);
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void repairingAStructuredOrphanStartsAFreshUserTurn(boolean structured, boolean restored) {
        Script model =
                structured
                        ? new Script("prose", "lookup", "lookup", "lookup", "answer")
                        : new Script("lookup", "lookup", "prose");
        try (ReActAgent agent =
                builder(model)
                        .maxIters(structured ? 2 : 1)
                        .structuredOutputGraceIters(1)
                        .enablePendingToolRecovery(true)
                        .hook(stopReply(model, 2))
                        .build()) {
            assertEquals(
                    GenerateReason.REASONING_STOP_REQUESTED,
                    agent.call(INPUT, Answer.class).block(TIMEOUT).getGenerateReason());
            List<Msg> next = List.of(new UserMessage("Another question"));
            RuntimeContext ctx = RuntimeContext.empty();
            if (restored) {
                ctx.put(AgentExecutionPosition.class, new AgentExecutionPosition(2, 1, 1, true));
            }
            if (structured) {
                Msg result = agent.call(next, Answer.class, ctx).block(TIMEOUT);
                assertEquals("ok", result.getStructuredData(Answer.class).value);
                assertEquals(List.of("generate_response"), model.schemas.get(4));
            } else {
                assertEquals("prose", agent.call(next, ctx).block(TIMEOUT).getTextContent());
            }
            assertTrue(model.schemas.get(2).contains("lookup"));
            assertFalse(model.forced.get(2));
            assertEquals(structured ? 2 : 1, business.calls.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void resumingAnOrdinaryToolPreservesTheSpentEarlyRetry(boolean externalResult) {
        Script model = new Script("prose", "lookup", "answer");
        try (ReActAgent agent =
                builder(model)
                        .maxIters(2)
                        .structuredOutputGraceIters(1)
                        .enablePendingToolRecovery(true)
                        .hook(stopReply(model, 2))
                        .build()) {
            assertEquals(
                    GenerateReason.REASONING_STOP_REQUESTED,
                    agent.call(INPUT, Answer.class).block(TIMEOUT).getGenerateReason());
            List<Msg> resume =
                    externalResult
                            ? List.of(new ToolResultMessage("id1", "lookup", "found"))
                            : List.of();
            Msg result = agent.call(resume, Answer.class).block(TIMEOUT);
            assertEquals(externalResult ? 0 : 1, business.calls.get());
            assertEquals(GenerateReason.MAX_ITERATIONS, result.getGenerateReason());
            assertEquals(List.of(), model.schemas.get(2));
        }
    }

    @ParameterizedTest
    @CsvSource({"1,false", "1,true", "2,false", "2,true"})
    void forcedRetryUnderNoneOffersOnlyTheResponseTool(int limit, boolean specific) {
        Script model = new Script("prose", "answer");
        model.specific = specific;
        assertTrue(
                call(builder(model).maxIters(limit).generateOptions(NO_TOOLS)).hasStructuredData());
        assertEquals(List.of(true, false), model.disabled);
        assertEquals(List.of(false, specific), model.forced);
        assertEquals(List.of("generate_response"), model.schemas.get(1));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void earlyRetryCannotExecuteBusinessToolsUnderNone(boolean specific) {
        Script model = new Script("prose", "lookup");
        model.specific = specific;
        Msg result =
                call(
                        builder(model)
                                .maxIters(2)
                                .structuredOutputGraceIters(1)
                                .generateOptions(NO_TOOLS));
        assertEquals(0, business.calls.get());
        assertEquals(List.of("generate_response"), model.schemas.get(1));
        assertEquals(GenerateReason.MAX_ITERATIONS, result.getGenerateReason());
    }

    private static Hook stopReply(Script model, int reply) {
        return new Hook() {
            @Override
            public <T extends HookEvent> Mono<T> onEvent(T event) {
                if (event instanceof PostReasoningEvent post && model.schemas.size() == reply)
                    post.stopAgent();
                return Mono.just(event);
            }
        };
    }
}
