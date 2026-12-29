/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.core.sop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.test.MockModel;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.RequestStopEvent;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.FinalAnswerDecision;
import io.agentscope.core.middleware.FinalAnswerInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.sop.state.SopPhase;
import io.agentscope.core.sop.state.SopStepRunState;
import io.agentscope.core.util.JsonUtils;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

class SopStepReActTest {

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void stoppingBeforeTheAgentStartsPreservesItsTask(boolean nativeOutput, boolean inReview) {
        var guard =
                new MiddlewareBase() {
                    private int calls;

                    @Override
                    public Flux<AgentEvent> onAgent(
                            Agent agent,
                            RuntimeContext ctx,
                            AgentInput input,
                            Function<AgentInput, Flux<AgentEvent>> next) {
                        if (++calls == 1) return Flux.just(new RequestStopEvent("wait"));
                        return next.apply(input);
                    }
                };
        var writer = model(nativeOutput, Map.of("handover", "first draft"));
        var reviewer = model(nativeOutput, Map.of("passed", true));
        var write = ReActAgent.builder().name("writer").model(writer);
        var review = ReActAgent.builder().name("reviewer").model(reviewer);
        (inReview ? review : write).middleware(guard);
        try (var executor = write.build();
                var verifier = review.build()) {
            var step =
                    new SopStep(
                            "Draft",
                            "Write a summary",
                            SopAgent.from(executor),
                            SopAgent.from(verifier));
            var engine = new SopEngine(new Sop("report", List.of(step)));
            var request = new SopInput.Messages(List.of(new UserMessage("Use EUR")));
            var context = RuntimeContext.builder().userId("alice").sessionId("report").build();

            engine.streamEvents(request, context).blockLast(Duration.ofSeconds(10));
            assertEquals(SopPhase.PENDING, engine.phase());
            assertTrue(engine.state().steps().get(0).getVerifications().isEmpty());
            engine.streamEvents(context).blockLast(Duration.ofSeconds(10));
            assertEquals(SopPhase.COMPLETED, engine.phase());
            assertEquals(1, writer.getCallCount());
            assertEquals(1, reviewer.getCallCount());
            var input = (inReview ? reviewer : writer).getLastMessages();
            assertTrue(
                    input.stream().anyMatch(m -> m.getTextContent().contains("Write a summary")));
            assertTrue(input.stream().anyMatch(m -> m.getTextContent().contains("Use EUR")));
            if (inReview) {
                assertTrue(
                        input.stream().anyMatch(m -> m.getTextContent().contains("first draft")));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anInterruptBetweenAgentsStopsTheVerifierAndTheNextStep(boolean beforeReview) {
        var waiting = Sinks.<Void>empty();
        var release = Sinks.<Void>empty();
        var guard =
                new MiddlewareBase() {
                    @Override
                    public Flux<AgentEvent> onAgent(
                            Agent agent,
                            RuntimeContext context,
                            AgentInput input,
                            Function<AgentInput, Flux<AgentEvent>> next) {
                        var gate =
                                Mono.defer(
                                        () -> {
                                            waiting.tryEmitEmpty();
                                            return release.asMono();
                                        });
                        return beforeReview
                                ? gate.thenMany(Flux.defer(() -> next.apply(input)))
                                : next.apply(input).concatWith(gate.thenMany(Flux.empty()));
                    }
                };
        var writer =
                ReActAgent.builder().name("writer").model(model(true, Map.of("handover", "draft")));
        var reviewer = model(true, Map.of("passed", true));
        var review = ReActAgent.builder().name("reviewer").model(reviewer);
        (beforeReview ? review : writer).middleware(guard);
        var publisher = model(true, Map.of("handover", "published"));
        try (var executor = writer.build();
                var verifier = review.build();
                var output = ReActAgent.builder().name("publisher").model(publisher).build()) {
            var draft =
                    new SopStep("Write", "Draft", SopAgent.from(executor), SopAgent.from(verifier));
            var publish = new SopStep("Publish", "Publish", SopAgent.from(output));
            var engine = new SopEngine(new Sop("report", List.of(draft, publish)));
            var context = RuntimeContext.builder().userId("alice").sessionId("report").build();
            var timeout = Duration.ofSeconds(10);

            StepVerifier.create(engine.streamEvents(context).then())
                    .then(() -> waiting.asMono().block(timeout))
                    .then(
                            () ->
                                    StepVerifier.create(
                                                    engine.streamEvents(
                                                            new SopInput.Interrupt(), context))
                                            .expectComplete()
                                            .verify(timeout))
                    .then(release::tryEmitEmpty)
                    .expectComplete()
                    .verify(timeout);
            var first = engine.state().steps().get(0);
            assertEquals(SopPhase.PENDING, first.getPhase());
            assertTrue(first.getVerifications().isEmpty());
            assertEquals(0, reviewer.getCallCount());
            assertEquals(0, publisher.getCallCount());

            engine.streamEvents(context).blockLast(timeout);
            assertEquals(SopPhase.COMPLETED, engine.phase());
            assertEquals(1, reviewer.getCallCount());
            assertEquals(1, publisher.getCallCount());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void verifierReceivesTheHandoverAcceptedByTheFinalAnswerGate(boolean nativeOutput) {
        var writer = model(nativeOutput, Map.of("handover", "private draft"));
        var reviewer = model(nativeOutput, Map.of("passed", true, "message", "ready"));
        MiddlewareBase gate =
                new MiddlewareBase() {
                    @Override
                    public Mono<FinalAnswerDecision> onFinalAnswer(
                            RuntimeContext context, FinalAnswerInput input) {
                        var replacement = new AssistantMessage("{\"handover\":\"public draft\"}");
                        return Mono.just(FinalAnswerDecision.accept(replacement));
                    }
                };
        try (var executor =
                        ReActAgent.builder().name("writer").model(writer).middleware(gate).build();
                var verifier = ReActAgent.builder().name("reviewer").model(reviewer).build()) {
            var step =
                    new SopStep(
                            "Draft",
                            "Write a summary",
                            SopAgent.from(executor),
                            SopAgent.from(verifier));
            var state = new SopStepRunState();
            var request = new SopInput.Messages(List.of(new UserMessage("Summarize the report")));
            var context = RuntimeContext.builder().userId("alice").sessionId("report").build();

            StepVerifier.create(step.streamEvents(request, state, context))
                    .thenConsumeWhile(event -> !(event instanceof AgentResultEvent))
                    .expectComplete()
                    .verify(Duration.ofSeconds(10));

            assertEquals(1, writer.getCallCount());
            assertEquals(1, reviewer.getCallCount());
            var submission = TextBlock.builder().text("public draft").build();
            assertEquals(List.of(submission), state.getSubmission());
            var reviewInput = reviewer.getLastMessages();
            assertTrue(reviewInput.stream().anyMatch(msg -> msg.getContent().contains(submission)));
            assertFalse(
                    reviewInput.stream()
                            .anyMatch(msg -> msg.getTextContent().contains("private draft")));
            assertEquals(SopPhase.COMPLETED, state.getPhase());
            assertEquals("ready", state.getVerifications().get(0).message());
        }
    }

    private static MockModel model(boolean nativeOutput, Map<String, Object> result) {
        if (!nativeOutput) {
            return MockModel.withToolCall("generate_response", "done", Map.of("response", result));
        }
        return new MockModel(JsonUtils.getJsonCodec().toJson(result)) {
            @Override
            public boolean supportsNativeStructuredOutput() {
                return true;
            }
        };
    }
}
