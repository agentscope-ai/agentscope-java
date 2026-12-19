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
import static org.junit.jupiter.api.Assertions.assertNull;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.test.MockModel;
import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.core.hook.PostCallEvent;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ReplyFinishedReason;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.model.ChatResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

class ReActAgentReplyFinishedReasonTest {
    @ParameterizedTest
    @CsvSource({
        "stop,,COMPLETED",
        "length,,LENGTH",
        "MAX_TOKENS,,LENGTH",
        "model_context_window_exceeded,,LENGTH",
        "incomplete,max_output_tokens,LENGTH",
        "incomplete,content_filter,COMPLETED"
    })
    void finalMessageAndEndEventAgree(
            String finish, String incompleteReason, ReplyFinishedReason expected) {
        ChatResponse response =
                ChatResponse.builder()
                        .content(List.of(TextBlock.builder().text("answer").build()))
                        .finishReason(finish)
                        .metadata(
                                incompleteReason == null
                                        ? Map.of()
                                        : Map.of(
                                                "openai.response.incomplete_reason",
                                                incompleteReason))
                        .build();
        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("test")
                        .model(new MockModel(messages -> List.of(response)))
                        .build()) {
            StepVerifier.create(agent.call("first"))
                    .assertNext(
                            msg -> {
                                assertEquals(expected, msg.getFinishedReason());
                                assertEquals(GenerateReason.MODEL_STOP, msg.getGenerateReason());
                                assertEquals(
                                        expected == ReplyFinishedReason.LENGTH,
                                        Boolean.TRUE.equals(
                                                msg.getMetadata()
                                                        .get(
                                                                MessageMetadataKeys
                                                                        .OUTPUT_LIMIT_REACHED)));
                            })
                    .expectComplete()
                    .verify(Duration.ofSeconds(10));
            List<Msg> context = agent.getAgentState().getContext();
            assertEquals(expected, context.get(context.size() - 1).getFinishedReason());
            verifyStream(agent, expected);
        }
    }

    @ParameterizedTest
    @CsvSource({"stop,EXCEED_MAX_ITERS", "length,LENGTH"})
    void forcedSummaryReportsItsOwnOutputLimit(String finish, ReplyFinishedReason expected) {
        AtomicInteger calls = new AtomicInteger();
        ChatResponse planning =
                ChatResponse.builder()
                        .content(List.of(ThinkingBlock.builder().thinking("planning").build()))
                        .build();
        ChatResponse summary =
                ChatResponse.builder()
                        .content(List.of(TextBlock.builder().text("summary").build()))
                        .finishReason(finish)
                        .build();
        MockModel model =
                new MockModel(
                        messages -> List.of(calls.getAndIncrement() % 2 == 0 ? planning : summary));
        try (ReActAgent agent =
                ReActAgent.builder().name("test").model(model).maxIters(1).build()) {
            StepVerifier.create(agent.call("first"))
                    .assertNext(
                            msg -> {
                                assertEquals("summary", msg.getTextContent());
                                assertEquals(
                                        GenerateReason.MAX_ITERATIONS, msg.getGenerateReason());
                                assertEquals(
                                        RunOutcome.Status.FAILED,
                                        RunOutcome.fromResult(msg).status());
                                assertEquals(expected, msg.getFinishedReason());
                            })
                    .expectComplete()
                    .verify(Duration.ofSeconds(10));
            verifyStream(agent, expected);
            assertEquals(4, calls.get());
        }
    }

    @SuppressWarnings("removal")
    @ParameterizedTest
    @CsvSource({"true,,,LENGTH", "false,,,", "true,COMPLETED,,COMPLETED", "true,,TOOL_SUSPENDED,"})
    void postCallReplacementRequiresRetainedEvidence(
            boolean keepMetadata,
            ReplyFinishedReason explicit,
            GenerateReason generation,
            ReplyFinishedReason expected) {
        Hook hook =
                new Hook() {
                    @Override
                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                        if (event instanceof PostCallEvent post) {
                            Msg original = post.getFinalMessage();
                            post.setFinalMessage(
                                    AssistantMessage.builder()
                                            .content(original.getContent())
                                            .metadata(
                                                    keepMetadata
                                                            ? Map.copyOf(original.getMetadata())
                                                            : Map.of())
                                            .generateReason(generation)
                                            .finishedReason(explicit)
                                            .build());
                        }
                        return Mono.just(event);
                    }
                };
        ChatResponse partial =
                ChatResponse.builder()
                        .content(List.of(TextBlock.builder().text("partial").build()))
                        .finishReason("length")
                        .build();
        MockModel model = new MockModel(messages -> List.of(partial));
        try (ReActAgent agent = ReActAgent.builder().name("test").model(model).hook(hook).build()) {
            StepVerifier.create(agent.call("first"))
                    .assertNext(msg -> assertEquals(expected, msg.getFinishedReason()))
                    .expectComplete()
                    .verify(Duration.ofSeconds(10));
            verifyStream(agent, expected);
        }
    }

    private static void verifyStream(ReActAgent agent, ReplyFinishedReason expected) {
        StepVerifier.create(
                        agent.streamEvents("second")
                                .filter(
                                        e ->
                                                e instanceof AgentResultEvent
                                                        || e instanceof AgentEndEvent))
                .assertNext(
                        e ->
                                assertEquals(
                                        expected,
                                        ((AgentResultEvent) e).getResult().getFinishedReason()))
                .assertNext(
                        e -> {
                            AgentEndEvent end = (AgentEndEvent) e;
                            assertEquals(expected, end.getFinishedReason());
                            assertNull(end.getError());
                        })
                .expectComplete()
                .verify(Duration.ofSeconds(10));
    }
}
