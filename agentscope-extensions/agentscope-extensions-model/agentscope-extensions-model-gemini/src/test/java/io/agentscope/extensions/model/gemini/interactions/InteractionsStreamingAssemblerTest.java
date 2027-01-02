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
import com.google.genai.gaos.models.interactions.Error;
import com.google.genai.gaos.models.interactions.ErrorEvent;
import com.google.genai.gaos.models.interactions.FunctionCallStep;
import com.google.genai.gaos.models.interactions.InteractionCompletedEvent;
import com.google.genai.gaos.models.interactions.InteractionCreatedEvent;
import com.google.genai.gaos.models.interactions.InteractionSSEEvent;
import com.google.genai.gaos.models.interactions.InteractionSSEStreamEvent;
import com.google.genai.gaos.models.interactions.InteractionSseEventInteraction;
import com.google.genai.gaos.models.interactions.InteractionSseEventInteractionStatus;
import com.google.genai.gaos.models.interactions.InteractionStatusUpdate;
import com.google.genai.gaos.models.interactions.InteractionStatusUpdateStatus;
import com.google.genai.gaos.models.interactions.ModelOutputStep;
import com.google.genai.gaos.models.interactions.StepDelta;
import com.google.genai.gaos.models.interactions.StepStart;
import com.google.genai.gaos.models.interactions.StepStop;
import com.google.genai.gaos.models.interactions.TextContent;
import com.google.genai.gaos.models.interactions.TextDelta;
import com.google.genai.gaos.models.interactions.ThoughtSignatureDelta;
import com.google.genai.gaos.models.interactions.ThoughtStep;
import com.google.genai.gaos.models.interactions.ThoughtSummaryDelta;
import com.google.genai.gaos.models.interactions.Usage;
import com.google.genai.gaos.utils.EventStream;
import com.google.genai.gaos.utils.JSON;
import io.agentscope.core.agent.accumulator.ReasoningContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.FinishReasons;
import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;

@Tag("unit")
class InteractionsStreamingAssemblerTest {

    private static final String MODEL = "gemini-2.5-flash";

    @Test
    void testAssemblesFullSevenEventStreamWithEmptyIdAndPreventsUsageDoubleCount()
            throws Exception {
        Usage step1Usage =
                Usage.builder().totalInputTokens(10).totalOutputTokens(5).totalTokens(15).build();
        Usage step2Usage =
                Usage.builder()
                        .totalInputTokens(20)
                        .totalOutputTokens(12)
                        .totalThoughtTokens(4)
                        .totalTokens(32)
                        .build();
        Usage finalUsage =
                Usage.builder()
                        .totalInputTokens(50)
                        .totalOutputTokens(30)
                        .totalThoughtTokens(10)
                        .totalToolUseTokens(5)
                        .totalCachedTokens(8)
                        .build();

        EventStream<InteractionSSEStreamEvent> stream =
                eventStreamOf(
                        InteractionCreatedEvent.builder()
                                .interaction(
                                        InteractionSseEventInteraction.builder()
                                                .id("")
                                                .status(
                                                        InteractionSseEventInteractionStatus
                                                                .IN_PROGRESS)
                                                .build())
                                .build(),
                        StepStart.builder().index(0).step(ThoughtStep.builder().build()).build(),
                        StepDelta.builder()
                                .index(0)
                                .delta(
                                        ThoughtSummaryDelta.builder()
                                                .content(new TextContent("Thinking..."))
                                                .build())
                                .build(),
                        StepDelta.builder()
                                .index(0)
                                .delta(
                                        ThoughtSignatureDelta.builder()
                                                .signature("sig_stream")
                                                .build())
                                .build(),
                        StepStop.builder().index(0).stepUsage(step1Usage).build(),
                        StepStart.builder()
                                .index(1)
                                .step(ModelOutputStep.builder().build())
                                .build(),
                        StepDelta.builder()
                                .index(1)
                                .delta(TextDelta.builder().text("Hello ").build())
                                .build(),
                        StepDelta.builder()
                                .index(1)
                                .delta(TextDelta.builder().text("world!").build())
                                .build(),
                        StepStop.builder().index(1).usage(step2Usage).stepUsage(step1Usage).build(),
                        StepStart.builder()
                                .index(2)
                                .step(
                                        FunctionCallStep.builder()
                                                .id("call_1")
                                                .name("lookup")
                                                .arguments(Map.of())
                                                .build())
                                .build(),
                        StepDelta.builder()
                                .index(2)
                                .delta(ArgumentsDelta.builder().arguments("{\"q\":\"ai\"}").build())
                                .build(),
                        StepStop.builder().index(2).usage(step2Usage).build(),
                        InteractionStatusUpdate.builder()
                                .interactionId("")
                                .status(InteractionStatusUpdateStatus.REQUIRES_ACTION)
                                .usage(step2Usage)
                                .build(),
                        InteractionCompletedEvent.builder()
                                .interaction(
                                        InteractionSseEventInteraction.builder()
                                                .id("")
                                                .status(
                                                        InteractionSseEventInteractionStatus
                                                                .REQUIRES_ACTION)
                                                .usage(finalUsage)
                                                .build())
                                .build());

        ReasoningContext reasoningContext = new ReasoningContext("assistant");
        List<ChatResponse> responses =
                InteractionsStreamingAssembler.assemble(stream, Instant.now(), MODEL)
                        .doOnNext(reasoningContext::processChunk)
                        .collectList()
                        .block();

        assertTrue(stream.isClosed());
        assertNotNull(responses);
        ChatResponse terminal = responses.get(responses.size() - 1);
        assertFalse(
                terminal.getMetadata()
                        .containsKey(GeminiInteractionsConstants.METADATA_INTERACTION_ID));
        assertEquals("requires_action", terminal.getFinishReason());
        assertEquals(55, terminal.getUsage().getInputTokens());
        assertEquals(40, terminal.getUsage().getOutputTokens());
        assertEquals(8, terminal.getUsage().getCachedTokens());

        Msg finalMsg = reasoningContext.buildFinalMessage();
        ThinkingBlock thinking = finalMsg.getFirstContentBlock(ThinkingBlock.class);
        assertEquals("Thinking...", thinking.getThinking());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> thoughts =
                (List<Map<String, Object>>)
                        thinking.getMetadata().get(GeminiInteractionsConstants.METADATA_THOUGHTS);
        assertEquals("sig_stream", thoughts.get(0).get("signature"));
        assertEquals("Hello world!", finalMsg.getTextContent());
        List<ToolUseBlock> calls = reasoningContext.getAllAccumulatedToolCalls();
        assertEquals(1, calls.size());
        assertEquals("ai", calls.get(0).getInput().get("q"));
    }

    @Test
    void testZeroArgToolAndSummaryLessSignatureThoughtEmittedOnStepStop() throws Exception {
        EventStream<InteractionSSEStreamEvent> stream =
                eventStreamOf(
                        StepStart.builder().index(0).step(ThoughtStep.builder().build()).build(),
                        StepDelta.builder()
                                .index(0)
                                .delta(
                                        ThoughtSignatureDelta.builder()
                                                .signature("sig_no_summary")
                                                .build())
                                .build(),
                        StepStop.builder().index(0).build(),
                        StepStart.builder()
                                .index(1)
                                .step(
                                        FunctionCallStep.builder()
                                                .id("call_zero")
                                                .name("get_time")
                                                .arguments(Map.of())
                                                .build())
                                .build(),
                        StepStop.builder().index(1).build(),
                        InteractionCompletedEvent.builder()
                                .interaction(
                                        InteractionSseEventInteraction.builder()
                                                .id("ix_zero")
                                                .status(
                                                        InteractionSseEventInteractionStatus
                                                                .REQUIRES_ACTION)
                                                .build())
                                .build());

        ReasoningContext context = new ReasoningContext("assistant");
        InteractionsStreamingAssembler.assemble(stream, Instant.now(), MODEL)
                .doOnNext(context::processChunk)
                .blockLast();

        Msg msg = context.buildFinalMessage();
        ThinkingBlock thinking = msg.getFirstContentBlock(ThinkingBlock.class);
        assertNotNull(thinking);
        assertEquals("", thinking.getThinking());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> thoughts =
                (List<Map<String, Object>>)
                        thinking.getMetadata().get(GeminiInteractionsConstants.METADATA_THOUGHTS);
        assertEquals("sig_no_summary", thoughts.get(0).get("signature"));
        assertFalse(thoughts.get(0).containsKey("summary"));

        List<ToolUseBlock> toolCalls = context.getAllAccumulatedToolCalls();
        assertEquals(1, toolCalls.size());
        assertEquals("call_zero", toolCalls.get(0).getId());
        assertEquals("get_time", toolCalls.get(0).getName());
        assertEquals(Map.of(), toolCalls.get(0).getInput());
    }

    @Test
    void testRequiresContinuationAndContinuationTokenMetadata() throws Exception {
        EventStream<InteractionSSEStreamEvent> stream =
                eventStreamOf(
                        StepStart.builder()
                                .index(0)
                                .step(ModelOutputStep.builder().build())
                                .build(),
                        StepDelta.builder()
                                .index(0)
                                .delta(TextDelta.builder().text("Long output...").build())
                                .build(),
                        StepStop.builder().index(0).build(),
                        InteractionStatusUpdate.builder()
                                .interactionId("ix_cont")
                                .status(InteractionStatusUpdateStatus.REQUIRES_CONTINUATION)
                                .continuationToken("ct_123")
                                .build(),
                        InteractionCompletedEvent.builder()
                                .interaction(
                                        InteractionSseEventInteraction.builder()
                                                .id("ix_cont")
                                                .status(
                                                        InteractionSseEventInteractionStatus
                                                                .REQUIRES_CONTINUATION)
                                                .continuationToken("ct_123")
                                                .build())
                                .build());

        List<ChatResponse> chunks =
                InteractionsStreamingAssembler.assemble(stream, Instant.now(), MODEL)
                        .collectList()
                        .block();
        assertNotNull(chunks);
        ChatResponse terminal = chunks.get(chunks.size() - 1);
        assertEquals("max_tokens", terminal.getFinishReason());
        assertTrue(
                FinishReasons.indicatesOutputLimit(
                        terminal.getFinishReason(), terminal.getMetadata()));
        assertEquals(
                "ct_123",
                terminal.getMetadata()
                        .get(GeminiInteractionsConstants.METADATA_CONTINUATION_TOKEN));
    }

    @Test
    void testErrorEventMissingIdDeserializationFailureAndCancelCloseEventStream() throws Exception {
        EventStream<InteractionSSEStreamEvent> errorEventStream =
                eventStreamOf(
                        ErrorEvent.builder()
                                .error(new Error("invalid_argument", "malformed request"))
                                .build());
        StepVerifier.create(
                        InteractionsStreamingAssembler.assemble(
                                errorEventStream, Instant.now(), MODEL))
                .expectErrorSatisfies(
                        t -> {
                            GeminiInteractionsModelException ex =
                                    assertInstanceOf(GeminiInteractionsModelException.class, t);
                            assertFalse(ex.isRetryable());
                            assertEquals("invalid_argument", ex.getErrorCode());
                        })
                .verify();
        assertTrue(errorEventStream.isClosed());

        String missingStatusSse =
                "data: {\"event_type\":\"interaction.completed\","
                        + "\"interaction\":{\"id\":\"ix_1\"}}\n\n";
        EventStream<InteractionSSEStreamEvent> missingStatusStream =
                new EventStream<>(
                        new ByteArrayInputStream(missingStatusSse.getBytes(StandardCharsets.UTF_8)),
                        new TypeReference<>() {},
                        JSON.getMapper(),
                        Optional.empty());
        StepVerifier.create(
                        InteractionsStreamingAssembler.assemble(
                                missingStatusStream, Instant.now(), MODEL))
                .expectErrorSatisfies(
                        t -> {
                            GeminiInteractionsModelException ex =
                                    assertInstanceOf(GeminiInteractionsModelException.class, t);
                            assertFalse(ex.isRetryable());
                            assertTrue(ex.getMessage().contains("deserialization"));
                        })
                .verify();
        assertTrue(missingStatusStream.isClosed());

        String invalidJsonSse = "data: {not-json\n\n";
        EventStream<InteractionSSEStreamEvent> invalidJsonStream =
                new EventStream<>(
                        new ByteArrayInputStream(invalidJsonSse.getBytes(StandardCharsets.UTF_8)),
                        new TypeReference<>() {},
                        JSON.getMapper(),
                        Optional.empty());
        StepVerifier.create(
                        InteractionsStreamingAssembler.assemble(
                                invalidJsonStream, Instant.now(), MODEL))
                .expectErrorSatisfies(
                        t -> {
                            GeminiInteractionsModelException ex =
                                    assertInstanceOf(GeminiInteractionsModelException.class, t);
                            assertFalse(ex.isRetryable());
                            assertTrue(ex.getMessage().contains("deserialization"));
                        })
                .verify();
        assertTrue(invalidJsonStream.isClosed());

        EventStream<InteractionSSEStreamEvent> cancellableStream =
                eventStreamOf(
                        StepStart.builder()
                                .index(0)
                                .step(ModelOutputStep.builder().build())
                                .build(),
                        StepDelta.builder()
                                .index(0)
                                .delta(TextDelta.builder().text("chunk1").build())
                                .build(),
                        StepDelta.builder()
                                .index(0)
                                .delta(TextDelta.builder().text("chunk2").build())
                                .build());
        StepVerifier.create(
                        InteractionsStreamingAssembler.assemble(
                                cancellableStream, Instant.now(), MODEL))
                .expectNextCount(1)
                .thenCancel()
                .verify();
        assertTrue(cancellableStream.isClosed());
    }

    @Test
    void testRecoversMissingIdInStatelessSseEventsAndIgnoresFutureUnknownObjectEvents()
            throws Exception {
        String sse =
                "data:"
                    + " {\"event_type\":\"interaction.created\",\"interaction\":{\"status\":\"in_progress\"}}\n\n"
                    + "data: {\"event_type\":\"future.custom_event\",\"foo\":\"bar\"}\n\n"
                    + "data:"
                    + " {\"event_type\":\"step.start\",\"index\":0,\"step\":{\"type\":\"model_output\",\"content\":[{\"type\":\"text\",\"text\":\"ok\"}]}}\n\n"
                    + "data:"
                    + " {\"event_type\":\"interaction.status_update\",\"status\":\"completed\",\"usage\":{\"total_input_tokens\":5,\"total_output_tokens\":2,\"total_tokens\":7}}\n\n"
                    + "data:"
                    + " {\"event_type\":\"interaction.completed\",\"interaction\":{\"status\":\"completed\",\"usage\":{\"total_input_tokens\":5,\"total_output_tokens\":2,\"total_tokens\":7}}}\n\n";
        EventStream<InteractionSSEStreamEvent> stream =
                new EventStream<>(
                        new ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8)),
                        new TypeReference<>() {},
                        JSON.getMapper(),
                        Optional.empty());

        List<ChatResponse> chunks =
                InteractionsStreamingAssembler.assemble(stream, Instant.now(), MODEL)
                        .collectList()
                        .block();

        assertTrue(stream.isClosed());
        assertNotNull(chunks);
        assertEquals(2, chunks.size());
        assertEquals(
                "ok",
                assertInstanceOf(TextBlock.class, chunks.get(0).getContent().get(0)).getText());
        ChatResponse terminal = chunks.get(1);
        assertEquals("completed", terminal.getFinishReason());
        assertFalse(
                terminal.getMetadata()
                        .containsKey(GeminiInteractionsConstants.METADATA_INTERACTION_ID));
        assertEquals(5, terminal.getUsage().getInputTokens());
        assertEquals(2, terminal.getUsage().getOutputTokens());
    }

    @Test
    void testRecoversLiveWireStatelessSseWithoutCreatedStatusOrIds() throws Exception {
        String liveSse =
                "event: interaction.created\n"
                    + "data:"
                    + " {\"interaction\":{\"object\":\"interaction\",\"model\":\"gemini-3.1-flash-lite\"},\"event_type\":\"interaction.created\"}\n\n"
                    + "event: interaction.status_update\n"
                    + "data:"
                    + " {\"status\":\"in_progress\",\"event_type\":\"interaction.status_update\"}\n\n"
                    + "event: step.start\n"
                    + "data:"
                    + " {\"event_type\":\"step.start\",\"index\":0,\"step\":{\"type\":\"thought\"}}\n\n"
                    + "event: step.delta\n"
                    + "data:"
                    + " {\"event_type\":\"step.delta\",\"index\":0,\"delta\":{\"type\":\"thought_signature\",\"signature\":\"sig_live_1\"}}\n\n"
                    + "event: step.stop\n"
                    + "data: {\"event_type\":\"step.stop\",\"index\":0}\n\n"
                    + "event: step.start\n"
                    + "data:"
                    + " {\"event_type\":\"step.start\",\"index\":1,\"step\":{\"type\":\"model_output\"}}\n\n"
                    + "event: step.delta\n"
                    + "data:"
                    + " {\"event_type\":\"step.delta\",\"index\":1,\"delta\":{\"type\":\"text\",\"text\":\"HELLO_INTERACTIONS\"}}\n\n"
                    + "event: step.stop\n"
                    + "data: {\"event_type\":\"step.stop\",\"index\":1}\n\n"
                    + "event: interaction.completed\n"
                    + "data:"
                    + " {\"interaction\":{\"status\":\"completed\",\"usage\":{\"total_input_tokens\":10,\"total_output_tokens\":4,\"total_tokens\":14,\"total_cached_tokens\":0,\"total_tool_use_tokens\":0,\"total_thought_tokens\":0},\"created\":\"2026-11-30T08:00:00Z\",\"updated\":\"2026-11-30T08:00:01Z\",\"service_tier\":\"standard\",\"object\":\"interaction\",\"model\":\"gemini-3.1-flash-lite\"},\"event_type\":\"interaction.completed\"}\n\n"
                    + "event: done\n"
                    + "data: [DONE]\n\n";
        EventStream<InteractionSSEStreamEvent> stream =
                new EventStream<>(
                        new ByteArrayInputStream(liveSse.getBytes(StandardCharsets.UTF_8)),
                        new TypeReference<>() {},
                        JSON.getMapper(),
                        Optional.of("[DONE]"));

        ReasoningContext context = new ReasoningContext("assistant");
        List<ChatResponse> chunks =
                InteractionsStreamingAssembler.assemble(stream, Instant.now(), MODEL)
                        .doOnNext(context::processChunk)
                        .collectList()
                        .block();

        assertTrue(stream.isClosed());
        assertNotNull(chunks);
        ChatResponse terminal = chunks.get(chunks.size() - 1);
        assertEquals("completed", terminal.getFinishReason());
        assertFalse(
                terminal.getMetadata()
                        .containsKey(GeminiInteractionsConstants.METADATA_INTERACTION_ID));
        assertEquals(
                "completed",
                terminal.getMetadata().get(GeminiInteractionsConstants.METADATA_STATUS));
        assertEquals(10, terminal.getUsage().getInputTokens());
        assertEquals(4, terminal.getUsage().getOutputTokens());
        assertEquals(14, terminal.getUsage().getTotalTokens());

        Msg finalMsg = context.buildFinalMessage();
        assertEquals("HELLO_INTERACTIONS", finalMsg.getTextContent());
        ThinkingBlock thinking = finalMsg.getFirstContentBlock(ThinkingBlock.class);
        assertNotNull(thinking);
        assertEquals("", thinking.getThinking());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> thoughts =
                (List<Map<String, Object>>)
                        thinking.getMetadata().get(GeminiInteractionsConstants.METADATA_THOUGHTS);
        assertEquals("sig_live_1", thoughts.get(0).get("signature"));
    }

    @Test
    void rejectsPrematureEofAfterText() throws Exception {
        EventStream<InteractionSSEStreamEvent> stream =
                eventStreamOf(
                        StepStart.builder()
                                .index(0)
                                .step(ModelOutputStep.builder().build())
                                .build(),
                        StepDelta.builder()
                                .index(0)
                                .delta(TextDelta.builder().text("partial").build())
                                .build());

        StepVerifier.create(InteractionsStreamingAssembler.assemble(stream, Instant.now(), MODEL))
                .expectNextMatches(
                        chunk ->
                                ((TextBlock) chunk.getContent().get(0)).getText().equals("partial"))
                .expectErrorSatisfies(InteractionsStreamingAssemblerTest::assertPrematureEof)
                .verify();
        assertTrue(stream.isClosed());
    }

    @Test
    void rejectsEmptyStreamWithoutCompletion() throws Exception {
        EventStream<InteractionSSEStreamEvent> stream = eventStreamOf();
        StepVerifier.create(InteractionsStreamingAssembler.assemble(stream, Instant.now(), MODEL))
                .expectErrorSatisfies(InteractionsStreamingAssemblerTest::assertPrematureEof)
                .verify();
        assertTrue(stream.isClosed());
    }

    @Test
    void rejectsCompletedStatusUpdateWithoutCompletionEvent() throws Exception {
        EventStream<InteractionSSEStreamEvent> stream =
                eventStreamOf(
                        StepStart.builder()
                                .index(0)
                                .step(ModelOutputStep.builder().build())
                                .build(),
                        StepDelta.builder()
                                .index(0)
                                .delta(TextDelta.builder().text("partial").build())
                                .build(),
                        StepStop.builder().index(0).build(),
                        InteractionStatusUpdate.builder()
                                .interactionId("ix")
                                .status(InteractionStatusUpdateStatus.COMPLETED)
                                .build());
        StepVerifier.create(InteractionsStreamingAssembler.assemble(stream, Instant.now(), MODEL))
                .expectNextMatches(
                        chunk ->
                                ((TextBlock) chunk.getContent().get(0)).getText().equals("partial"))
                .expectErrorSatisfies(InteractionsStreamingAssemblerTest::assertPrematureEof)
                .verify();
        assertTrue(stream.isClosed());
    }

    @Test
    void acceptsServerCancelledCompletionEvent() throws Exception {
        EventStream<InteractionSSEStreamEvent> stream =
                eventStreamOf(
                        InteractionCompletedEvent.builder()
                                .interaction(
                                        InteractionSseEventInteraction.builder()
                                                .id("ix_cancelled")
                                                .status(
                                                        InteractionSseEventInteractionStatus
                                                                .CANCELLED)
                                                .build())
                                .build());
        StepVerifier.create(InteractionsStreamingAssembler.assemble(stream, Instant.now(), MODEL))
                .expectNextMatches(chunk -> "cancelled".equals(chunk.getFinishReason()))
                .verifyComplete();
        assertTrue(stream.isClosed());
    }

    @Test
    void rejectsDoneSentinelWithoutCompletionEvent() {
        EventStream<InteractionSSEStreamEvent> stream =
                new EventStream<>(
                        new ByteArrayInputStream(
                                "data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8)),
                        new TypeReference<>() {},
                        JSON.getMapper(),
                        Optional.of("[DONE]"));
        StepVerifier.create(InteractionsStreamingAssembler.assemble(stream, Instant.now(), MODEL))
                .expectErrorSatisfies(InteractionsStreamingAssemblerTest::assertPrematureEof)
                .verify();
        assertTrue(stream.isClosed());
    }

    @Test
    void preservesFailedStatusErrorAtEof() throws Exception {
        EventStream<InteractionSSEStreamEvent> stream =
                eventStreamOf(
                        InteractionStatusUpdate.builder()
                                .interactionId("ix_failed")
                                .status(InteractionStatusUpdateStatus.FAILED)
                                .build());
        StepVerifier.create(InteractionsStreamingAssembler.assemble(stream, Instant.now(), MODEL))
                .expectErrorSatisfies(
                        error -> {
                            GeminiInteractionsModelException ex =
                                    assertInstanceOf(GeminiInteractionsModelException.class, error);
                            assertFalse(ex.isRetryable());
                            assertTrue(ex.getMessage().contains("status=failed"));
                        })
                .verify();
        assertTrue(stream.isClosed());
    }

    private static void assertPrematureEof(Throwable error) {
        GeminiInteractionsModelException ex =
                assertInstanceOf(GeminiInteractionsModelException.class, error);
        assertTrue(ex.isRetryable());
        assertInstanceOf(EOFException.class, ex.getCause());
    }

    private static EventStream<InteractionSSEStreamEvent> eventStreamOf(
            InteractionSSEEvent... events) throws Exception {
        StringBuilder sse = new StringBuilder();
        for (InteractionSSEEvent event : events) {
            String json = JSON.getMapper().writeValueAsString(event);
            sse.append("data: ").append(json).append("\n\n");
        }
        return new EventStream<>(
                new ByteArrayInputStream(sse.toString().getBytes(StandardCharsets.UTF_8)),
                new TypeReference<>() {},
                JSON.getMapper(),
                Optional.empty());
    }
}
