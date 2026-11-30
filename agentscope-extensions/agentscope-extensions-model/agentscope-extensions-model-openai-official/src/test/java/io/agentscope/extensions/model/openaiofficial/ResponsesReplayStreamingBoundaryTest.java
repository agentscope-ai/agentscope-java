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
package io.agentscope.extensions.model.openaiofficial;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.openai.core.JsonValue;
import com.openai.core.ObjectMappers;
import com.openai.models.responses.Response;
import com.openai.models.responses.ResponseFunctionToolCall;
import com.openai.models.responses.ResponseInputItem;
import com.openai.models.responses.ResponseOutputItem;
import com.openai.models.responses.ResponseReasoningItem;
import com.openai.models.responses.ResponseStatus;
import com.openai.models.responses.ResponseStreamEvent;
import com.openai.models.responses.ResponseToolSearchCall;
import io.agentscope.core.agent.accumulator.ReasoningContext;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolUseBlock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Independent review probes for candidate regressions; no live API. */
class ResponsesReplayStreamingBoundaryTest {
    private static ResponseOutputItem reasoning() {
        return ResponseOutputItem.ofReasoning(
                ResponseReasoningItem.builder()
                        .id("rs_review")
                        .encryptedContent("opaque_review")
                        .summary(
                                List.of(
                                        ResponseReasoningItem.Summary.builder()
                                                .text("original summary")
                                                .build()))
                        .build());
    }

    private static Msg message(Response response) {
        var parsed = ResponsesResponseParser.parse(response, "review", Instant.now());
        return Msg.builder()
                .role(MsgRole.ASSISTANT)
                .content(parsed.getContent())
                .metadata(parsed.getMetadata())
                .build();
    }

    private static List<ResponseInputItem> replay(Msg msg) {
        var result = new ArrayList<ResponseInputItem>();
        ResponsesRequestMapper.mapAssistantMessage(msg, result);
        return result;
    }

    @Test
    void skippedBlankFunctionNameMustNotReappearThroughRawReplay() {
        Msg msg =
                message(
                        TestSdkFixtures.completedResponse(
                                List.of(
                                        reasoning(),
                                        TestSdkFixtures.functionCallItem("call_review", " ", "{}"),
                                        TestSdkFixtures.messageItem("answer"))));
        assertFalse(
                replay(msg).stream().anyMatch(ResponseInputItem::isFunctionCall),
                "Parser deliberately skipped the blank name; replay must preserve that decision");
    }

    @Test
    void editingOnlyThinkingSummaryMustInvalidateOriginalOpaqueSnapshot() {
        Msg msg =
                message(
                        TestSdkFixtures.completedResponse(
                                List.of(reasoning(), TestSdkFixtures.messageItem("answer"))));
        List<ContentBlock> edited =
                msg.getContent().stream()
                        .map(
                                block -> {
                                    if (block instanceof ThinkingBlock thinking) {
                                        return (ContentBlock)
                                                ThinkingBlock.builder()
                                                        .thinking("edited summary")
                                                        .metadata(thinking.getMetadata())
                                                        .build();
                                    }
                                    return block;
                                })
                        .toList();
        assertFalse(
                replay(msg.withContent(edited)).stream().anyMatch(ResponseInputItem::isReasoning),
                "A current summary edit must not silently restore original summary and opaque"
                        + " data");
    }

    @Test
    void optionalReplayCaptureMustNotBreakExistingMinimalStreamingReasoningTerminal()
            throws Exception {
        // Compatibility characterization: old terminal code reads encrypted_content but never
        // summary. A compatible endpoint may send summary deltas and omit summary at terminal.
        ResponseOutputItem terminalItem =
                ObjectMappers.jsonMapper()
                        .readValue(
                                "{\"type\":\"reasoning\",\"id\":\"rs_review\"}",
                                ResponseOutputItem.class);
        Response response = TestSdkFixtures.completedResponse(List.of(terminalItem));
        List<ResponseStreamEvent> events =
                List.of(
                        TestSdkFixtures.reasoningSummaryDeltaEvent("already streamed", "rs_review"),
                        TestSdkFixtures.completedEvent(response));
        var chunks =
                assertDoesNotThrow(
                        () ->
                                ResponsesStreamingAssembler.assemble(
                                                TestSdkFixtures.streamOf(events),
                                                "review",
                                                Instant.now())
                                        .collectList()
                                        .block());
        assertEquals(2, chunks.size());
    }

    @Test
    void incompleteClientSearchWithoutCallIdMustStillEmitIncompleteTerminal() {
        // SDK permits nullable call_id and incomplete status. There is no output_item.done
        // event when the call is interrupted before becoming dispatchable.
        var item =
                ResponseOutputItem.ofToolSearchCall(
                        ResponseToolSearchCall.builder()
                                .id("ts_incomplete")
                                .arguments(JsonValue.from(Map.of("query", "weather")))
                                .callId((String) null)
                                .execution(ResponseToolSearchCall.Execution.CLIENT)
                                .status(ResponseToolSearchCall.Status.INCOMPLETE)
                                .build());
        Response response =
                TestSdkFixtures.completedResponse(List.of(item)).toBuilder()
                        .status(ResponseStatus.INCOMPLETE)
                        .build();
        var chunks =
                assertDoesNotThrow(
                        () ->
                                ResponsesStreamingAssembler.assemble(
                                                TestSdkFixtures.streamOf(
                                                        List.of(
                                                                TestSdkFixtures.incompleteEvent(
                                                                        response))),
                                                "review",
                                                Instant.now())
                                        .collectList()
                                        .block());
        assertEquals("incomplete", chunks.get(chunks.size() - 1).getFinishReason());
    }

    @Test
    @SuppressWarnings("unchecked")
    void syntacticallyValidButDriftedRawItemsMustNotOverrideCurrentText() {
        Msg original =
                message(
                        TestSdkFixtures.completedResponse(
                                List.of(
                                        reasoning(),
                                        TestSdkFixtures.messageItem("current answer"))));
        var metadata = new HashMap<>(original.getMetadata());
        var snapshot =
                new HashMap<>(
                        (Map<String, Object>)
                                metadata.get(OpenAIOfficialConstants.MD_RESPONSE_REPLAY));
        var raw = new ArrayList<>((List<String>) snapshot.get("items"));
        raw.set(1, raw.get(1).replace("current answer", "stale answer"));
        snapshot.put("items", raw);
        metadata.put(OpenAIOfficialConstants.MD_RESPONSE_REPLAY, snapshot);
        // This models a partial snapshot migration/corruption, not attacker-controlled metadata.
        // A fail-closed provider exception or content fallback is acceptable.
        try {
            for (var item : replay(original.withMetadata(metadata))) {
                try {
                    assertFalse(
                            ObjectMappers.jsonMapper()
                                    .writeValueAsString(item)
                                    .contains("stale answer"),
                            "Raw list is not tied to its stored projection");
                } catch (java.io.IOException e) {
                    throw new AssertionError(e);
                }
            }
        } catch (OpenAIOfficialModelException acceptableFailClosed) {
            // Acceptable alternative to fallback when a persisted snapshot is inconsistent.
        }
    }

    @Test
    void parallelArgumentArrivalOrderDoesNotInvalidateOriginalWireOrder() {
        var first =
                ResponseOutputItem.ofFunctionCall(
                        ResponseFunctionToolCall.builder()
                                .id("fc_a")
                                .callId("call_a")
                                .name("lookup")
                                .arguments("{\"x\":1}")
                                .build());
        var second =
                ResponseOutputItem.ofFunctionCall(
                        ResponseFunctionToolCall.builder()
                                .id("fc_b")
                                .callId("call_b")
                                .name("lookup")
                                .arguments("{\"x\":2}")
                                .build());
        var response = TestSdkFixtures.completedResponse(List.of(reasoning(), first, second));
        var chunks =
                ResponsesStreamingAssembler.assemble(
                                TestSdkFixtures.streamOf(
                                        List.of(
                                                TestSdkFixtures.outputItemAddedEvent(first),
                                                TestSdkFixtures.outputItemAddedEvent(second),
                                                TestSdkFixtures.reasoningSummaryDeltaEvent(
                                                        "original summary", "rs_review"),
                                                TestSdkFixtures.functionCallArgsDeltaEvent(
                                                        "{\"x\":2}", "fc_b"),
                                                TestSdkFixtures.functionCallArgsDeltaEvent(
                                                        "{\"x\":1}", "fc_a"),
                                                TestSdkFixtures.completedEvent(response))),
                                "review",
                                Instant.now())
                        .collectList()
                        .block();
        var context = new ReasoningContext("assistant");
        chunks.forEach(context::processChunk);
        var msg = context.buildFinalMessage();
        assertEquals(
                List.of("call_b", "call_a"),
                msg.getContentBlocks(ToolUseBlock.class).stream()
                        .map(ToolUseBlock::getId)
                        .toList());
        var items = replay(msg);
        assertEquals(1, items.stream().filter(ResponseInputItem::isReasoning).count());
        assertEquals(
                List.of("call_a", "call_b"),
                items.stream()
                        .filter(ResponseInputItem::isFunctionCall)
                        .map(item -> item.asFunctionCall().callId())
                        .toList());
    }

    @Test
    void terminalOnlyReasoningRemainsReplayableWithoutInventingVisibleSummaryDeltas() {
        var response = TestSdkFixtures.completedResponse(List.of(reasoning()));
        var chunks =
                ResponsesStreamingAssembler.assemble(
                                TestSdkFixtures.streamOf(
                                        List.of(TestSdkFixtures.completedEvent(response))),
                                "review",
                                Instant.now())
                        .collectList()
                        .block();
        var context = new ReasoningContext("assistant");
        chunks.forEach(context::processChunk);
        var msg = context.buildFinalMessage();
        assertEquals("", msg.getFirstContentBlock(ThinkingBlock.class).getThinking());
        assertEquals(
                "opaque_review", replay(msg).get(0).asReasoning().encryptedContent().orElseThrow());
    }
}
