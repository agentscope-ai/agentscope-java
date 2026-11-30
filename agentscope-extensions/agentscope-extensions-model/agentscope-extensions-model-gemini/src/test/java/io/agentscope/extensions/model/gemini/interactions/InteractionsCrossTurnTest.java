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
package io.agentscope.extensions.model.gemini.interactions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.core.type.TypeReference;
import com.google.genai.gaos.models.interactions.ArgumentsDelta;
import com.google.genai.gaos.models.interactions.CreateModelInteraction;
import com.google.genai.gaos.models.interactions.FunctionCallStep;
import com.google.genai.gaos.models.interactions.FunctionResultStep;
import com.google.genai.gaos.models.interactions.ImageContent;
import com.google.genai.gaos.models.interactions.Interaction;
import com.google.genai.gaos.models.interactions.InteractionCompletedEvent;
import com.google.genai.gaos.models.interactions.InteractionSSEEvent;
import com.google.genai.gaos.models.interactions.InteractionSSEStreamEvent;
import com.google.genai.gaos.models.interactions.InteractionSseEventInteraction;
import com.google.genai.gaos.models.interactions.InteractionSseEventInteractionStatus;
import com.google.genai.gaos.models.interactions.InteractionStatus;
import com.google.genai.gaos.models.interactions.ModelOutputStep;
import com.google.genai.gaos.models.interactions.Step;
import com.google.genai.gaos.models.interactions.StepDelta;
import com.google.genai.gaos.models.interactions.StepStart;
import com.google.genai.gaos.models.interactions.StepStop;
import com.google.genai.gaos.models.interactions.TextContent;
import com.google.genai.gaos.models.interactions.TextDelta;
import com.google.genai.gaos.models.interactions.ThoughtSignatureDelta;
import com.google.genai.gaos.models.interactions.ThoughtStep;
import com.google.genai.gaos.models.interactions.ThoughtSummaryDelta;
import com.google.genai.gaos.models.interactions.Usage;
import com.google.genai.gaos.models.interactions.UserInputStep;
import com.google.genai.gaos.models.operations.CreateInteractionRequest;
import com.google.genai.gaos.models.operations.CreateInteractionResponse;
import com.google.genai.gaos.utils.EventStream;
import com.google.genai.gaos.utils.Headers;
import com.google.genai.gaos.utils.JSON;
import com.google.genai.gaos.utils.transport.HttpRequest;
import com.google.genai.gaos.utils.transport.HttpResponse;
import io.agentscope.core.agent.accumulator.ReasoningContext;
import io.agentscope.core.formatter.JsonSchema;
import io.agentscope.core.formatter.ResponseFormat;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("unit")
class InteractionsCrossTurnTest {

    private static final String MODEL = "gemini-2.5-flash";

    @Test
    void testStreamingAndNonStreamingEquivalenceAndFullToolThoughtSignatureRoundTrip() {
        Interaction unaryTurn1 =
                Interaction.builder()
                        .id("ix_1")
                        .status(InteractionStatus.REQUIRES_ACTION)
                        .steps(
                                List.of(
                                        ThoughtStep.builder()
                                                .signature("sig_t1")
                                                .summary(List.of(new TextContent("Plan A. ")))
                                                .build(),
                                        ThoughtStep.builder()
                                                .signature("sig_t2")
                                                .summary(List.of(new TextContent("Plan B.")))
                                                .build(),
                                        ModelOutputStep.builder()
                                                .content(List.of(new TextContent("Checking...")))
                                                .build(),
                                        FunctionCallStep.builder()
                                                .id("call_weather")
                                                .name("weather")
                                                .arguments(Map.of("city", "Tokyo"))
                                                .build(),
                                        FunctionCallStep.builder()
                                                .id("call_clock")
                                                .name("clock")
                                                .arguments(Map.of())
                                                .build()))
                        .usage(Usage.builder().totalInputTokens(20).totalOutputTokens(10).build())
                        .build();

        GeminiInteractionsChatModel unaryModel =
                new GeminiInteractionsChatModel(
                        "key", null, MODEL, false, null, null, req -> unaryResponse(unaryTurn1));

        ReasoningContext unaryCtx = new ReasoningContext("assistant");
        unaryModel.stream(List.of(userMsg("Check Tokyo weather & time")), List.of(), null)
                .doOnNext(unaryCtx::processChunk)
                .blockLast();
        Msg unaryMsg = unaryCtx.buildFinalMessage();

        List<CreateInteractionRequest> recordedRequests = new CopyOnWriteArrayList<>();
        AtomicInteger streamTurn = new AtomicInteger();
        GeminiInteractionsChatModel streamingModel =
                new GeminiInteractionsChatModel(
                        "key",
                        null,
                        MODEL,
                        true,
                        null,
                        null,
                        req -> {
                            recordedRequests.add(req);
                            if (streamTurn.getAndIncrement() == 0) {
                                return streamResponse(
                                        sseStream(
                                                StepStart.builder()
                                                        .index(0)
                                                        .step(ThoughtStep.builder().build())
                                                        .build(),
                                                StepDelta.builder()
                                                        .index(0)
                                                        .delta(
                                                                ThoughtSummaryDelta.builder()
                                                                        .content(
                                                                                new TextContent(
                                                                                        "Plan A. "))
                                                                        .build())
                                                        .build(),
                                                StepDelta.builder()
                                                        .index(0)
                                                        .delta(
                                                                ThoughtSignatureDelta.builder()
                                                                        .signature("sig_t1")
                                                                        .build())
                                                        .build(),
                                                StepStop.builder().index(0).build(),
                                                StepStart.builder()
                                                        .index(1)
                                                        .step(ThoughtStep.builder().build())
                                                        .build(),
                                                StepDelta.builder()
                                                        .index(1)
                                                        .delta(
                                                                ThoughtSummaryDelta.builder()
                                                                        .content(
                                                                                new TextContent(
                                                                                        "Plan B."))
                                                                        .build())
                                                        .build(),
                                                StepDelta.builder()
                                                        .index(1)
                                                        .delta(
                                                                ThoughtSignatureDelta.builder()
                                                                        .signature("sig_t2")
                                                                        .build())
                                                        .build(),
                                                StepStop.builder().index(1).build(),
                                                StepStart.builder()
                                                        .index(2)
                                                        .step(ModelOutputStep.builder().build())
                                                        .build(),
                                                StepDelta.builder()
                                                        .index(2)
                                                        .delta(
                                                                TextDelta.builder()
                                                                        .text("Checking...")
                                                                        .build())
                                                        .build(),
                                                StepStop.builder().index(2).build(),
                                                StepStart.builder()
                                                        .index(3)
                                                        .step(
                                                                FunctionCallStep.builder()
                                                                        .id("call_weather")
                                                                        .name("weather")
                                                                        .arguments(Map.of())
                                                                        .build())
                                                        .build(),
                                                StepDelta.builder()
                                                        .index(3)
                                                        .delta(
                                                                ArgumentsDelta.builder()
                                                                        .arguments(
                                                                                "{\"city\":\"Tokyo\"}")
                                                                        .build())
                                                        .build(),
                                                StepStop.builder().index(3).build(),
                                                StepStart.builder()
                                                        .index(4)
                                                        .step(
                                                                FunctionCallStep.builder()
                                                                        .id("call_clock")
                                                                        .name("clock")
                                                                        .arguments(Map.of())
                                                                        .build())
                                                        .build(),
                                                StepStop.builder().index(4).build(),
                                                InteractionCompletedEvent.builder()
                                                        .interaction(
                                                                InteractionSseEventInteraction
                                                                        .builder()
                                                                        .id("ix_1")
                                                                        .status(
                                                                                InteractionSseEventInteractionStatus
                                                                                        .REQUIRES_ACTION)
                                                                        .build())
                                                        .build()));
                            }
                            return streamResponse(
                                    sseStream(
                                            StepStart.builder()
                                                    .index(0)
                                                    .step(ModelOutputStep.builder().build())
                                                    .build(),
                                            StepDelta.builder()
                                                    .index(0)
                                                    .delta(
                                                            TextDelta.builder()
                                                                    .text("Sunny in Tokyo")
                                                                    .build())
                                                    .build(),
                                            StepStop.builder().index(0).build(),
                                            InteractionCompletedEvent.builder()
                                                    .interaction(
                                                            InteractionSseEventInteraction.builder()
                                                                    .id("ix_2")
                                                                    .status(
                                                                            InteractionSseEventInteractionStatus
                                                                                    .COMPLETED)
                                                                    .build())
                                                    .build()));
                        });

        ReasoningContext streamCtx = new ReasoningContext("assistant");
        streamingModel.stream(List.of(userMsg("Check Tokyo weather & time")), List.of(), null)
                .doOnNext(streamCtx::processChunk)
                .blockLast();
        Msg streamMsg = streamCtx.buildFinalMessage();

        // Streaming vs non-streaming equivalence
        assertEquals(unaryMsg.getTextContent(), streamMsg.getTextContent());
        ThinkingBlock unaryThinking = unaryMsg.getFirstContentBlock(ThinkingBlock.class);
        ThinkingBlock streamThinking = streamMsg.getFirstContentBlock(ThinkingBlock.class);
        assertEquals(unaryThinking.getThinking(), streamThinking.getThinking());
        assertEquals(unaryThinking.getMetadata(), streamThinking.getMetadata());
        assertEquals(
                unaryMsg.getContentBlocks(ToolUseBlock.class),
                streamMsg.getContentBlocks(ToolUseBlock.class));

        // Turn 2: feed Turn 1 assistant msg + multimodal tool results back
        Msg toolMsg =
                Msg.builder()
                        .role(MsgRole.TOOL)
                        .content(
                                List.of(
                                        ToolResultBlock.of(
                                                "call_weather",
                                                "weather",
                                                List.of(
                                                        TextBlock.builder().text("22C").build(),
                                                        ImageBlock.builder()
                                                                .source(
                                                                        Base64Source.builder()
                                                                                .mediaType(
                                                                                        "image/png")
                                                                                .data("c3Vu")
                                                                                .build())
                                                                .build())),
                                        ToolResultBlock.of(
                                                "call_clock",
                                                "clock",
                                                TextBlock.builder().text("15:00").build())))
                        .build();

        ReasoningContext turn2Ctx = new ReasoningContext("assistant");
        streamingModel.stream(
                        List.of(userMsg("Check Tokyo weather & time"), streamMsg, toolMsg),
                        List.of(),
                        null)
                .doOnNext(turn2Ctx::processChunk)
                .blockLast();
        assertEquals("Sunny in Tokyo", turn2Ctx.buildFinalMessage().getTextContent());

        CreateInteractionRequest turn2Req = recordedRequests.get(1);
        assertFalse(turn2Req.automaticContinuation().orElseThrow());
        CreateModelInteraction turn2Body =
                turn2Req.body().orElseThrow().createModelInteraction().orElseThrow();
        assertFalse(turn2Body.store().orElseThrow());

        List<Step> replayedSteps = turn2Body.input().orElseThrow().arrayOfStep().orElseThrow();
        assertEquals(8, replayedSteps.size());
        assertInstanceOf(UserInputStep.class, replayedSteps.get(0));
        ThoughtStep t1 = assertInstanceOf(ThoughtStep.class, replayedSteps.get(1));
        assertEquals("sig_t1", t1.signature().orElseThrow());
        ThoughtStep t2 = assertInstanceOf(ThoughtStep.class, replayedSteps.get(2));
        assertEquals("sig_t2", t2.signature().orElseThrow());
        assertInstanceOf(ModelOutputStep.class, replayedSteps.get(3));
        assertEquals(
                "call_weather",
                assertInstanceOf(FunctionCallStep.class, replayedSteps.get(4)).id().orElseThrow());
        assertEquals(
                Map.of(),
                assertInstanceOf(FunctionCallStep.class, replayedSteps.get(5))
                        .arguments()
                        .orElseThrow());
        FunctionResultStep weatherResult =
                assertInstanceOf(FunctionResultStep.class, replayedSteps.get(6));
        assertInstanceOf(
                ImageContent.class,
                weatherResult
                        .result()
                        .orElseThrow()
                        .arrayOfFunctionResultSubcontent()
                        .orElseThrow()
                        .get(1));
        assertEquals(
                "15:00",
                assertInstanceOf(FunctionResultStep.class, replayedSteps.get(7))
                        .result()
                        .orElseThrow()
                        .string()
                        .orElseThrow());
    }

    @Test
    void testIncludeThoughtsFalseSignatureOnlyRoundTrip() {
        List<CreateInteractionRequest> recorded = new CopyOnWriteArrayList<>();
        AtomicInteger turn = new AtomicInteger();

        GeminiInteractionsChatModel model =
                new GeminiInteractionsChatModel(
                        "key",
                        null,
                        MODEL,
                        true,
                        GenerateOptions.builder().includeThoughts(false).build(),
                        null,
                        req -> {
                            recorded.add(req);
                            if (turn.getAndIncrement() == 0) {
                                return streamResponse(
                                        sseStream(
                                                StepStart.builder()
                                                        .index(0)
                                                        .step(ThoughtStep.builder().build())
                                                        .build(),
                                                StepDelta.builder()
                                                        .index(0)
                                                        .delta(
                                                                ThoughtSignatureDelta.builder()
                                                                        .signature("sig_silent")
                                                                        .build())
                                                        .build(),
                                                StepStop.builder().index(0).build(),
                                                StepStart.builder()
                                                        .index(1)
                                                        .step(
                                                                FunctionCallStep.builder()
                                                                        .id("call_1")
                                                                        .name("ping")
                                                                        .arguments(Map.of())
                                                                        .build())
                                                        .build(),
                                                StepStop.builder().index(1).build(),
                                                InteractionCompletedEvent.builder()
                                                        .interaction(
                                                                InteractionSseEventInteraction
                                                                        .builder()
                                                                        .id("ix_silent")
                                                                        .status(
                                                                                InteractionSseEventInteractionStatus
                                                                                        .REQUIRES_ACTION)
                                                                        .build())
                                                        .build()));
                            }
                            return streamResponse(
                                    sseStream(
                                            StepStart.builder()
                                                    .index(0)
                                                    .step(ModelOutputStep.builder().build())
                                                    .build(),
                                            StepDelta.builder()
                                                    .index(0)
                                                    .delta(TextDelta.builder().text("pong").build())
                                                    .build(),
                                            StepStop.builder().index(0).build(),
                                            InteractionCompletedEvent.builder()
                                                    .interaction(
                                                            InteractionSseEventInteraction.builder()
                                                                    .id("ix_silent2")
                                                                    .status(
                                                                            InteractionSseEventInteractionStatus
                                                                                    .COMPLETED)
                                                                    .build())
                                                    .build()));
                        });

        ReasoningContext ctx = new ReasoningContext("assistant");
        model.stream(List.of(userMsg("ping")), List.of(), null)
                .doOnNext(ctx::processChunk)
                .blockLast();
        Msg turn1Msg = ctx.buildFinalMessage();
        ThinkingBlock tb = turn1Msg.getFirstContentBlock(ThinkingBlock.class);
        assertNotNull(tb);
        assertEquals("", tb.getThinking());

        Msg toolResult =
                Msg.builder()
                        .role(MsgRole.TOOL)
                        .content(
                                List.of(
                                        ToolResultBlock.of(
                                                "call_1",
                                                "ping",
                                                TextBlock.builder().text("ok").build())))
                        .build();
        model.stream(List.of(userMsg("ping"), turn1Msg, toolResult), List.of(), null).blockLast();

        List<Step> turn2Steps =
                recorded.get(1)
                        .body()
                        .orElseThrow()
                        .createModelInteraction()
                        .orElseThrow()
                        .input()
                        .orElseThrow()
                        .arrayOfStep()
                        .orElseThrow();
        ThoughtStep replayedThought = assertInstanceOf(ThoughtStep.class, turn2Steps.get(1));
        assertEquals("sig_silent", replayedThought.signature().orElseThrow());
        assertTrue(replayedThought.summary().isEmpty());
    }

    @Test
    void testMultiAgentFormatterAndStructuredOutputWithToolsRoundTrip() {
        List<CreateInteractionRequest> recorded = new CopyOnWriteArrayList<>();
        GeminiInteractionsChatModel model =
                new GeminiInteractionsChatModel(
                        "key",
                        null,
                        MODEL,
                        false,
                        null,
                        new InteractionsMultiAgentFormatter(),
                        req -> {
                            recorded.add(req);
                            return unaryResponse(
                                    Interaction.builder()
                                            .id("ix_ma")
                                            .status(InteractionStatus.COMPLETED)
                                            .steps(
                                                    List.of(
                                                            ModelOutputStep.builder()
                                                                    .content(
                                                                            List.of(
                                                                                    new TextContent(
                                                                                            "{\"ok\":true}")))
                                                                    .build()))
                                            .build());
                        });

        Msg alice = Msg.builder().name("Alice").role(MsgRole.USER).textContent("Ask Bob").build();
        Msg bob = Msg.builder().name("Bob").role(MsgRole.ASSISTANT).textContent("Calling").build();
        Msg toolCallTurn =
                Msg.builder()
                        .name("Bob")
                        .role(MsgRole.ASSISTANT)
                        .content(
                                List.of(
                                        ToolUseBlock.builder()
                                                .id("c1")
                                                .name("verify")
                                                .input(Map.of("x", 1))
                                                .build()))
                        .build();
        Msg toolResultTurn =
                Msg.builder()
                        .role(MsgRole.TOOL)
                        .content(
                                List.of(
                                        ToolResultBlock.of(
                                                "c1",
                                                "verify",
                                                TextBlock.builder().text("valid").build())))
                        .build();

        ToolSchema verifyTool =
                ToolSchema.builder()
                        .name("verify")
                        .description("Verify value")
                        .parameters(Map.of("type", "object", "properties", Map.of()))
                        .build();
        GenerateOptions options =
                GenerateOptions.builder()
                        .responseFormat(
                                ResponseFormat.jsonSchema(
                                        JsonSchema.builder()
                                                .name("VerifyResult")
                                                .schema(
                                                        Map.of(
                                                                "type",
                                                                "object",
                                                                "properties",
                                                                Map.of(
                                                                        "ok",
                                                                        Map.of("type", "boolean"))))
                                                .build()))
                        .build();

        model.stream(
                        List.of(alice, bob, toolCallTurn, toolResultTurn),
                        List.of(verifyTool),
                        options)
                .blockLast();

        CreateModelInteraction body =
                recorded.get(0).body().orElseThrow().createModelInteraction().orElseThrow();
        assertTrue(body.responseFormat().isPresent());
        assertEquals(1, body.tools().orElseThrow().size());
        List<Step> steps = body.input().orElseThrow().arrayOfStep().orElseThrow();
        assertEquals(3, steps.size());
        UserInputStep mergedHistory = assertInstanceOf(UserInputStep.class, steps.get(0));
        String historyText =
                assertInstanceOf(TextContent.class, mergedHistory.content().orElseThrow().get(0))
                        .text()
                        .orElseThrow();
        assertTrue(historyText.contains("Alice: Ask Bob"));
        assertTrue(historyText.contains("Bob: Calling"));
        assertInstanceOf(FunctionCallStep.class, steps.get(1));
        assertInstanceOf(FunctionResultStep.class, steps.get(2));
    }

    private static Msg userMsg(String text) {
        return Msg.builder().role(MsgRole.USER).textContent(text).build();
    }

    private static CreateInteractionResponse unaryResponse(Interaction interaction) {
        return CreateInteractionResponse.builder()
                .statusCode(200)
                .contentType("application/json")
                .rawResponse(rawHttpResponse(200, "{}"))
                .interaction(interaction)
                .build();
    }

    private static CreateInteractionResponse streamResponse(
            EventStream<InteractionSSEStreamEvent> events) {
        return CreateInteractionResponse.builder()
                .statusCode(200)
                .contentType("text/event-stream")
                .rawResponse(rawHttpResponse(200, ""))
                .build()
                .withEvents(events);
    }

    private static EventStream<InteractionSSEStreamEvent> sseStream(InteractionSSEEvent... events) {
        try {
            StringBuilder sse = new StringBuilder();
            for (InteractionSSEEvent event : events) {
                sse.append("data: ")
                        .append(JSON.getMapper().writeValueAsString(event))
                        .append("\n\n");
            }
            return new EventStream<>(
                    new ByteArrayInputStream(sse.toString().getBytes(StandardCharsets.UTF_8)),
                    new TypeReference<>() {},
                    JSON.getMapper(),
                    Optional.empty());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static HttpResponse<InputStream> rawHttpResponse(int code, String body) {
        return new HttpResponse<>(
                HttpRequest.builder()
                        .method("POST")
                        .uri(
                                URI.create(
                                        "https://generativelanguage.googleapis.com/v1/interactions"))
                        .build(),
                code,
                Headers.EMPTY,
                new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
    }
}
