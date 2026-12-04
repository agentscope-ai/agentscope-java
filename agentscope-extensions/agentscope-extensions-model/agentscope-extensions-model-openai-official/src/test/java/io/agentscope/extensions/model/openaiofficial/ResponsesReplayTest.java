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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openai.core.ObjectMappers;
import com.openai.models.responses.Response;
import com.openai.models.responses.ResponseInputItem;
import com.openai.models.responses.ResponseOutputItem;
import com.openai.models.responses.ResponseReasoningItem;
import io.agentscope.core.agent.accumulator.ReasoningContext;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolCallState;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.util.JsonUtils;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ResponsesReplayTest {
    private static ResponseOutputItem reasoning(String id, String text, String encrypted) {
        return ResponseOutputItem.ofReasoning(
                ResponseReasoningItem.builder()
                        .id(id)
                        .summary(
                                List.of(ResponseReasoningItem.Summary.builder().text(text).build()))
                        .encryptedContent(encrypted)
                        .build());
    }

    private static Msg message(Response response) {
        var parsed = ResponsesResponseParser.parse(response, "test", Instant.now());
        var context = new ReasoningContext("assistant");
        context.processChunk(parsed);
        return context.buildFinalMessage();
    }

    private static Msg fixture() {
        return message(
                TestSdkFixtures.completedResponse(
                        List.of(
                                reasoning("rs_a", "before", "opaque_a"),
                                        TestSdkFixtures.webSearchItem(),
                                reasoning("rs_b", "after", "opaque_b"),
                                        TestSdkFixtures.messageItem("answer"))));
    }

    private static List<ResponseInputItem> replay(Msg msg) {
        var result = new ArrayList<ResponseInputItem>();
        ResponsesRequestMapper.mapMessage(msg, result);
        return result;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> json(ResponseInputItem item) throws Exception {
        return JsonUtils.getJsonCodec()
                .fromJson(ObjectMappers.jsonMapper().writeValueAsString(item), Map.class);
    }

    @Test
    void keepsEachItemIdSummaryPayloadAndPositionAfterJsonRoundTrip() throws Exception {
        var original = fixture();
        Msg restored =
                JsonUtils.getJsonCodec()
                        .fromJson(JsonUtils.getJsonCodec().toJson(original), Msg.class);
        var items = replay(restored);
        assertEquals(
                List.of("reasoning", "web_search_call", "reasoning", "message"),
                items.stream()
                        .map(
                                item -> {
                                    try {
                                        return json(item).get("type");
                                    } catch (Exception e) {
                                        throw new AssertionError(e);
                                    }
                                })
                        .toList());
        assertEquals("rs_a", items.get(0).asReasoning().id());
        assertEquals("before", items.get(0).asReasoning().summary().get(0).text());
        assertEquals("opaque_a", items.get(0).asReasoning().encryptedContent().orElseThrow());
        assertEquals("rs_b", items.get(2).asReasoning().id());
        assertEquals("after", items.get(2).asReasoning().summary().get(0).text());
        assertEquals("opaque_b", items.get(2).asReasoning().encryptedContent().orElseThrow());
    }

    @Test
    void changedTextRebuildsCurrentContentWithoutRestoringOldTextOrReasoning() throws Exception {
        Msg original = fixture();
        List<ContentBlock> edited =
                original.getContent().stream()
                        .map(
                                block ->
                                        block instanceof TextBlock
                                                ? TextBlock.builder().text("edited answer").build()
                                                : block)
                        .toList();
        var items = replay(original.withContent(edited));
        assertFalse(items.stream().anyMatch(ResponseInputItem::isReasoning));
        assertEquals("edited answer", json(items.get(0)).get("content"));
        assertEquals(
                2, items.size(), "current text and one server item, with no duplicate raw output");
        assertEquals("answer", original.getTextContent(), "source history remains unchanged");
    }

    private static Msg functionFixture() {
        return message(
                TestSdkFixtures.completedResponse(
                        List.of(
                                reasoning("rs_a", "before", "opaque_a"),
                                reasoning("rs_b", "after", "opaque_b"),
                                TestSdkFixtures.functionCallItem(
                                        "call", "lookup", "{\"z\":null,\"a\":1}"))));
    }

    private static Msg replaceFunction(Msg msg, String arguments) {
        List<ContentBlock> content =
                msg.getContent().stream()
                        .map(
                                block -> {
                                    if (!(block instanceof ToolUseBlock tool)) return block;
                                    return ToolUseBlock.builder()
                                            .id(tool.getId())
                                            .name(tool.getName())
                                            .input(Map.of())
                                            .content(arguments)
                                            .metadata(tool.getMetadata())
                                            .build()
                                            .withState(ToolCallState.ALLOWED);
                                })
                        .toList();
        return msg.withContent(content);
    }

    @Test
    void changedArgumentsInvalidateReplayButJsonKeyOrderAndPermissionStateDoNot() throws Exception {
        var original = functionFixture();
        var reordered = replay(replaceFunction(original, "{ \"a\": 1, \"z\": null }"));
        assertEquals(2, reordered.stream().filter(ResponseInputItem::isReasoning).count());
        var edited = replay(replaceFunction(original, "{\"a\":2,\"z\":null}"));
        assertFalse(edited.stream().anyMatch(ResponseInputItem::isReasoning));
        assertEquals("{\"a\":2,\"z\":null}", edited.get(0).asFunctionCall().arguments());
    }

    @Test
    void rewritingAsUserHistoryDoesNotRestoreAssistantSnapshot() throws Exception {
        var original = fixture();
        var rewritten =
                Msg.builder()
                        .role(MsgRole.USER)
                        .name("another-agent")
                        .textContent("rewritten history")
                        .metadata(original.getMetadata())
                        .build();
        var items = replay(rewritten);
        assertEquals(1, items.size());
        assertEquals("user", json(items.get(0)).get("role"));
        assertTrue(json(items.get(0)).get("content").toString().contains("rewritten history"));
    }

    @Test
    void legacySingleReasoningAndPlainAssistantRemainCompatible() {
        var legacy =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(
                                List.of(
                                        ThinkingBlock.builder()
                                                .thinking("legacy summary")
                                                .metadata(
                                                        Map.of(
                                                                OpenAIOfficialConstants
                                                                        .MD_REASONING_ENCRYPTED_CONTENT,
                                                                "legacy opaque"))
                                                .build(),
                                        TextBlock.builder().text("legacy answer").build()))
                        .build();
        assertEquals(
                "legacy opaque",
                replay(legacy).get(0).asReasoning().encryptedContent().orElseThrow());
        var plain = Msg.builder().role(MsgRole.ASSISTANT).textContent("plain").build();
        assertEquals(1, replay(plain).size());
    }

    @Test
    void changedServerResultDisplayInvalidatesSnapshotWithoutChangingLegacyReplaySemantics() {
        var original = fixture();
        List<ContentBlock> edited =
                original.getContent().stream()
                        .map(
                                block -> {
                                    if (!(block instanceof ToolResultBlock result)) return block;
                                    return ToolResultBlock.builder()
                                            .id(result.getId())
                                            .name(result.getName())
                                            .metadata(result.getMetadata())
                                            .state(result.getState())
                                            .output(
                                                    List.of(
                                                            TextBlock.builder()
                                                                    .text("changed search result")
                                                                    .build()))
                                            .build();
                                })
                        .toList();
        var items = replay(original.withContent(edited));
        assertFalse(items.stream().anyMatch(ResponseInputItem::isReasoning));
        assertEquals(2, items.size(), "current text and existing provider tool replay");
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "{\"version\":2}", "{\"version\":1.5}"})
    void malformedEnvelopeFailsWithAProviderException(String value) {
        var original = fixture();
        var metadata = new HashMap<>(original.getMetadata());
        metadata.put(
                OpenAIOfficialConstants.MD_RESPONSE_REPLAY,
                JsonUtils.getJsonCodec().fromJson(value, Object.class));
        assertThrows(
                OpenAIOfficialModelException.class, () -> replay(original.withMetadata(metadata)));
    }

    @Test
    @SuppressWarnings("unchecked")
    void invalidRawItemsCannotPartlyReplayOrInjectAnotherRole() {
        var original = fixture();
        var metadata = new HashMap<>(original.getMetadata());
        var snapshot =
                new HashMap<>(
                        (Map<String, Object>)
                                metadata.get(OpenAIOfficialConstants.MD_RESPONSE_REPLAY));
        var entries = new ArrayList<>((List<String>) snapshot.get("items"));
        entries.add("{\"type\":\"message\",\"role\":\"system\",\"content\":\"wrong role\"}");
        snapshot.put("items", entries);
        metadata.put(OpenAIOfficialConstants.MD_RESPONSE_REPLAY, snapshot);
        var destination = new ArrayList<ResponseInputItem>();
        assertThrows(
                OpenAIOfficialModelException.class,
                () ->
                        ResponsesRequestMapper.mapAssistantMessage(
                                original.withMetadata(metadata), destination));
        assertTrue(destination.isEmpty());
    }

    @Test
    void malformedFunctionArgumentsNeverGainRawReplay() {
        var parsed =
                ResponsesResponseParser.parse(
                        TestSdkFixtures.completedResponse(
                                List.of(
                                        reasoning("rs_a", "before", "opaque_a"),
                                        TestSdkFixtures.functionCallItem(
                                                "call", "lookup", "{\"broken\":"))),
                        "test",
                        Instant.now());
        assertFalse(parsed.getMetadata().containsKey(OpenAIOfficialConstants.MD_RESPONSE_REPLAY));
    }

    @Test
    void jsonLookingStringsInsideToolInputRemainSignificant() {
        var original =
                message(
                        TestSdkFixtures.completedResponse(
                                List.of(
                                        reasoning("rs_a", "before", "opaque_a"),
                                        TestSdkFixtures.functionCallItem(
                                                "call",
                                                "lookup",
                                                "{\"arguments\":\"{\\\"x\\\":1}\"}"))));
        var changed = replaceFunction(original, "{\"arguments\":\"{\\\"x\\\": 1}\"}");
        var replayed = replay(changed);
        assertFalse(replayed.stream().anyMatch(ResponseInputItem::isReasoning));
        assertEquals(
                "{\"arguments\":\"{\\\"x\\\": 1}\"}", replayed.get(0).asFunctionCall().arguments());
    }

    @Test
    void removingThinkingContentAlsoRemovesEncryptedReplay() {
        var original = fixture();
        var edited =
                original.withContent(
                        original.getContent().stream()
                                .filter(block -> !(block instanceof ThinkingBlock))
                                .toList());
        assertFalse(replay(edited).stream().anyMatch(ResponseInputItem::isReasoning));
    }
}
