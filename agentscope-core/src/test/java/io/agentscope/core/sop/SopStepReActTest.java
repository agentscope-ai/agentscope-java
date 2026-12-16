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
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.test.MockModel;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.FinalAnswerDecision;
import io.agentscope.core.middleware.FinalAnswerInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.sop.state.SopPhase;
import io.agentscope.core.sop.state.SopStepRunState;
import io.agentscope.core.util.JsonUtils;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

class SopStepReActTest {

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
