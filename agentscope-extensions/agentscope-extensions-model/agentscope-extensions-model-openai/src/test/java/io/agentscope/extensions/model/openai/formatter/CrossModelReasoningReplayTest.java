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
package io.agentscope.extensions.model.openai.formatter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.agent.accumulator.ReasoningContext;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ModelProvenance;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.extensions.model.openai.dto.OpenAIFunction;
import io.agentscope.extensions.model.openai.dto.OpenAIMessage;
import io.agentscope.extensions.model.openai.dto.OpenAIReasoningDetail;
import io.agentscope.extensions.model.openai.dto.OpenAIToolCall;
import io.agentscope.extensions.model.openai.exception.BadRequestException;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CrossModelReasoningReplayTest {

    private MockWebServer mockServer;

    @BeforeEach
    void setUp() throws IOException {
        mockServer = new MockWebServer();
        mockServer.start();
    }

    @AfterEach
    void tearDown() throws IOException {
        mockServer.shutdown();
    }

    @Test
    void stripsForeignReasoningDetailsAndSignaturesAcrossModelsWhilePreservingSameModel()
            throws Exception {
        String baseUrl = mockServer.url("/v1").toString();
        mockServer.enqueue(
                sseResponse(
                        """
                        {"id":"mm-1","object":"chat.completion.chunk","model":"MiniMax-M3","choices":[{
                          "index":0,
                          "delta":{
                            "role":"assistant",
                            "reasoning_content":"step 1 thinking",
                            "reasoning_details":[
                              {"id":"reasoning-text-1","type":"reasoning.text","format":"MiniMax-response-v1","index":0,"text":"step 1 thinking"}
                            ],
                            "content":"minimax answer",
                            "tool_calls":[{
                              "index":0,"id":"call_1","type":"function",
                              "thought_signature":"sig-minimax",
                              "function":{"name":"lookup","arguments":"{\\"q\\":\\"a\\"}"}
                            }]
                          },
                          "finish_reason":"tool_calls"
                        }]}
                        """));

        OpenAIChatModel miniMax =
                OpenAIChatModel.builder()
                        .apiKey("test-key")
                        .baseUrl(baseUrl)
                        .modelName("MiniMax-M3")
                        .stream(true)
                        .build();
        Msg userMsg = userMsg("start");
        Msg miniMaxHistory = persistRoundTrip(collectTurn(miniMax, List.of(userMsg)));
        assertEquals(
                "openai", miniMaxHistory.getMetadata().get(MessageMetadataKeys.MODEL_PROVIDER));
        assertEquals(
                "MiniMax-M3", miniMaxHistory.getMetadata().get(MessageMetadataKeys.MODEL_NAME));
        assertEquals(
                ModelProvenance.endpointFingerprint(baseUrl),
                miniMaxHistory.getMetadata().get(MessageMetadataKeys.MODEL_ENDPOINT));
        assertNotNull(mockServer.takeRequest(5, TimeUnit.SECONDS));

        String originalPersistedJson = JsonUtils.getJsonCodec().toJson(miniMaxHistory);

        // 1. Cross-model replay (MiniMax-M3 -> kimi-k2.8-preview on same gateway): strip bound
        // metadata
        mockServer.enqueue(simpleSseAnswer("kimi ok"));
        OpenAIChatModel kimi =
                OpenAIChatModel.builder()
                        .apiKey("test-key")
                        .baseUrl(baseUrl)
                        .modelName("kimi-k2.8-preview")
                        .stream(true)
                        .build();
        collectTurn(kimi, List.of(userMsg, miniMaxHistory, userMsg("follow up")));
        RecordedRequest kimiRequest = mockServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(kimiRequest);
        JsonNode kimiAssistant =
                JsonUtils.getJsonCodec()
                        .fromJson(kimiRequest.getBody().readUtf8(), JsonNode.class)
                        .path("messages")
                        .path(1);
        assertFalse(kimiAssistant.has("reasoning_details"));
        assertEquals("step 1 thinking", kimiAssistant.path("reasoning_content").asText());
        assertEquals("minimax answer", kimiAssistant.path("content").asText());
        assertFalse(
                kimiAssistant.path("tool_calls").path(0).path("function").has("thought_signature"));
        assertEquals(originalPersistedJson, JsonUtils.getJsonCodec().toJson(miniMaxHistory));

        // 2. Same model + same endpoint (with trailing slash variation): preserve without streaming
        // index
        mockServer.enqueue(simpleSseAnswer("minimax ok"));
        OpenAIChatModel sameMiniMax =
                OpenAIChatModel.builder()
                        .apiKey("test-key")
                        .baseUrl(baseUrl + "/")
                        .modelName("MiniMax-M3")
                        .stream(true)
                        .build();
        collectTurn(sameMiniMax, List.of(userMsg, miniMaxHistory, userMsg("continue")));
        RecordedRequest sameRequest = mockServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(sameRequest);
        JsonNode sameAssistant =
                JsonUtils.getJsonCodec()
                        .fromJson(sameRequest.getBody().readUtf8(), JsonNode.class)
                        .path("messages")
                        .path(1);
        assertTrue(sameAssistant.path("reasoning_details").isArray());
        assertEquals(1, sameAssistant.path("reasoning_details").size());
        assertFalse(sameAssistant.path("reasoning_details").path(0).has("index"));
        assertEquals(
                "sig-minimax",
                sameAssistant
                        .path("tool_calls")
                        .path(0)
                        .path("function")
                        .path("thought_signature")
                        .asText());

        // 3. Same model name on a different gateway endpoint: strip bound metadata
        mockServer.enqueue(simpleSseAnswer("other endpoint ok"));
        OpenAIChatModel otherEndpointMiniMax =
                OpenAIChatModel.builder()
                        .apiKey("test-key")
                        .baseUrl(mockServer.url("/alt/v1").toString())
                        .modelName("MiniMax-M3")
                        .stream(true)
                        .build();
        collectTurn(otherEndpointMiniMax, List.of(userMsg, miniMaxHistory, userMsg("switch host")));
        RecordedRequest altRequest = mockServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(altRequest);
        JsonNode altAssistant =
                JsonUtils.getJsonCodec()
                        .fromJson(altRequest.getBody().readUtf8(), JsonNode.class)
                        .path("messages")
                        .path(1);
        assertFalse(altAssistant.has("reasoning_details"));
        assertEquals("step 1 thinking", altAssistant.path("reasoning_content").asText());
        assertFalse(
                altAssistant.path("tool_calls").path(0).path("function").has("thought_signature"));
    }

    @Test
    void stripsLegacyUntaggedPersistedHistoryAndInvalidSameModelTypes() {
        OpenAIReasoningDetail miniMaxDetail = new OpenAIReasoningDetail();
        miniMaxDetail.setId("reasoning-text-1");
        miniMaxDetail.setType("reasoning.text");
        miniMaxDetail.setFormat("MiniMax-response-v1");
        miniMaxDetail.setText("legacy thinking");

        Msg legacyMsg =
                persistRoundTrip(
                        Msg.builder()
                                .role(MsgRole.ASSISTANT)
                                .name("assistant")
                                .content(
                                        List.of(
                                                ThinkingBlock.builder()
                                                        .thinking("legacy thinking")
                                                        .metadata(
                                                                Map.of(
                                                                        ThinkingBlock
                                                                                .METADATA_REASONING_DETAILS,
                                                                        List.of(miniMaxDetail)))
                                                        .build(),
                                                TextBlock.builder().text("legacy reply").build()))
                                .build());

        OpenAIChatFormatter formatter = new OpenAIChatFormatter();
        GenerateOptions kimiOptions =
                GenerateOptions.builder()
                        .modelName("kimi-k2.8-preview")
                        .baseUrl("https://gateway-a.example.com/v1")
                        .build();
        List<OpenAIMessage> legacyFormatted = formatter.format(List.of(legacyMsg), kimiOptions);
        assertNull(legacyFormatted.get(0).getReasoningDetails());
        assertEquals("legacy thinking", legacyFormatted.get(0).getReasoningContent());
        assertEquals("legacy reply", legacyFormatted.get(0).getContentAsString());

        // Same model/endpoint carrying malformed type="text" is also stripped cleanly (with or
        // without target options)
        OpenAIReasoningDetail invalidTypeDetail =
                reasoningDetail("reasoning-text-1", "text", null, "bad type thinking");
        Msg sameModelBadType =
                assistantWithReasoning(
                        "kimi-k2.8-preview",
                        ModelProvenance.endpointFingerprint("https://gateway-a.example.com/v1"),
                        invalidTypeDetail,
                        "bad type thinking",
                        "reply");
        List<OpenAIMessage> badTypeFormatted =
                formatter.format(List.of(sameModelBadType), kimiOptions);
        assertNull(badTypeFormatted.get(0).getReasoningDetails());
        assertEquals("bad type thinking", badTypeFormatted.get(0).getReasoningContent());
        List<OpenAIMessage> noOptionsBadType = formatter.format(List.of(sameModelBadType));
        assertNull(noOptionsBadType.get(0).getReasoningDetails());
        assertEquals("bad type thinking", noOptionsBadType.get(0).getReasoningContent());
    }

    @Test
    void retriesOnceOnSameModelReasoningRejectionAndPersistsResetMarkerForNextTurn()
            throws Exception {
        String baseUrl = mockServer.url("/v1").toString();
        String endpoint = ModelProvenance.endpointFingerprint(baseUrl);
        Msg turn1 =
                persistRoundTrip(
                        assistantWithReasoning(
                                "kimi-k2.8-preview",
                                endpoint,
                                reasoningDetail(
                                        "rs_1", "reasoning.text", "moonshot-v1", "prior thought"),
                                "prior thought",
                                "turn1 answer"));

        // First attempt hits HTTP 400 reasoning_details rejection; repair retry succeeds with new
        // detail
        mockServer.enqueue(
                new MockResponse()
                        .setResponseCode(400)
                        .setHeader("Content-Type", "application/json")
                        .setBody(
                                "{\"error\":{\"message\":\"the reasoning_details at position 1"
                                        + " entry 0 has an invalid"
                                        + " type\",\"type\":\"invalid_request_error\"}}"));
        mockServer.enqueue(
                sseResponse(
                        """
                        {"id":"kimi-2","object":"chat.completion.chunk","model":"kimi-k2.8-preview","choices":[{
                          "index":0,
                          "delta":{
                            "role":"assistant",
                            "reasoning_content":"repaired thought",
                            "reasoning_details":[
                              {"id":"rs_2","type":"reasoning.text","format":"moonshot-v1","index":0,"text":"repaired thought"}
                            ],
                            "content":"repaired answer"
                          },
                          "finish_reason":"stop"
                        }]}
                        """));

        OpenAIChatModel kimi =
                OpenAIChatModel.builder()
                        .apiKey("test-key")
                        .baseUrl(baseUrl)
                        .modelName("kimi-k2.8-preview")
                        .stream(true)
                        .build();

        Msg turn2 =
                persistRoundTrip(collectTurn(kimi, List.of(userMsg("q1"), turn1, userMsg("q2"))));
        assertEquals("repaired answer", turn2.getTextContent());
        assertEquals(
                Boolean.TRUE, turn2.getMetadata().get(MessageMetadataKeys.REASONING_REPLAY_RESET));

        RecordedRequest firstAttempt = mockServer.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest repairAttempt = mockServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(firstAttempt);
        assertNotNull(repairAttempt);
        JsonNode firstBody =
                JsonUtils.getJsonCodec()
                        .fromJson(firstAttempt.getBody().readUtf8(), JsonNode.class);
        JsonNode repairBody =
                JsonUtils.getJsonCodec()
                        .fromJson(repairAttempt.getBody().readUtf8(), JsonNode.class);
        assertTrue(firstBody.path("messages").path(1).has("reasoning_details"));
        assertFalse(repairBody.path("messages").path(1).has("reasoning_details"));
        assertEquals(
                "prior thought",
                repairBody.path("messages").path(1).path("reasoning_content").asText());

        // Turn 3: reset marker on turn2 strips turn1's reasoning_details proactively, keeps turn2's
        mockServer.enqueue(simpleSseAnswer("turn3 ok"));
        collectTurn(kimi, List.of(userMsg("q1"), turn1, userMsg("q2"), turn2, userMsg("q3")));
        RecordedRequest turn3Request = mockServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(turn3Request);
        JsonNode turn3Msgs =
                JsonUtils.getJsonCodec()
                        .fromJson(turn3Request.getBody().readUtf8(), JsonNode.class)
                        .path("messages");
        assertFalse(turn3Msgs.path(1).has("reasoning_details"));
        assertEquals("prior thought", turn3Msgs.path(1).path("reasoning_content").asText());
        assertTrue(turn3Msgs.path(3).has("reasoning_details"));
        assertEquals(
                "rs_2", turn3Msgs.path(3).path("reasoning_details").path(0).path("id").asText());
    }

    @Test
    void retriesOnceOnNonStreamingReasoningRejectionAndPersistsResetMarker() throws Exception {
        String baseUrl = mockServer.url("/v1").toString();
        String endpoint = ModelProvenance.endpointFingerprint(baseUrl);
        Msg turn1 =
                assistantWithReasoning(
                        "kimi-k2.8-preview",
                        endpoint,
                        reasoningDetail("rs_1", "reasoning.text", "moonshot-v1", "prior thought"),
                        "prior thought",
                        "turn1 answer");

        mockServer.enqueue(
                new MockResponse()
                        .setResponseCode(400)
                        .setHeader("Content-Type", "application/json")
                        .setBody(
                                "{\"error\":{\"message\":\"the reasoning_details at position 1"
                                        + " entry 0 has an invalid"
                                        + " type\",\"type\":\"invalid_request_error\"}}"));
        mockServer.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setBody(
                                "{\"id\":\"kimi-ns\",\"object\":\"chat.completion\","
                                    + "\"model\":\"kimi-k2.8-preview\",\"choices\":[{\"index\":0,"
                                    + "\"message\":{\"role\":\"assistant\",\"content\":\"non-stream"
                                    + " repaired\"},\"finish_reason\":\"stop\"}]}"));

        OpenAIChatModel kimi =
                OpenAIChatModel.builder()
                        .apiKey("test-key")
                        .baseUrl(baseUrl)
                        .modelName("kimi-k2.8-preview")
                        .stream(false)
                        .build();

        Msg turn2 = collectTurn(kimi, List.of(userMsg("q1"), turn1, userMsg("q2")));
        assertEquals("non-stream repaired", turn2.getTextContent());
        assertEquals(
                Boolean.TRUE, turn2.getMetadata().get(MessageMetadataKeys.REASONING_REPLAY_RESET));
        assertNotNull(mockServer.takeRequest(5, TimeUnit.SECONDS));
        RecordedRequest repaired = mockServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(repaired);
        JsonNode repairedAssistant =
                JsonUtils.getJsonCodec()
                        .fromJson(repaired.getBody().readUtf8(), JsonNode.class)
                        .path("messages")
                        .path(1);
        assertFalse(repairedAssistant.has("reasoning_details"));
    }

    @Test
    void doesNotRepairUnrelatedBadRequest() {
        String baseUrl = mockServer.url("/v1").toString();
        String endpoint = ModelProvenance.endpointFingerprint(baseUrl);
        Msg history =
                assistantWithReasoning(
                        "kimi-k2.8-preview",
                        endpoint,
                        reasoningDetail("rs_1", "reasoning.text", null, "thought"),
                        "thought",
                        "answer");

        mockServer.enqueue(
                new MockResponse()
                        .setResponseCode(400)
                        .setHeader("Content-Type", "application/json")
                        .setBody(
                                "{\"error\":{\"message\":\"max_tokens must be"
                                        + " positive\",\"type\":\"invalid_request_error\"}}"));

        OpenAIChatModel kimi =
                OpenAIChatModel.builder()
                        .apiKey("test-key")
                        .baseUrl(baseUrl)
                        .modelName("kimi-k2.8-preview")
                        .stream(true)
                        .build();

        assertThrows(
                BadRequestException.class,
                () -> collectTurn(kimi, List.of(userMsg("q1"), history, userMsg("q2"))));
        assertEquals(1, mockServer.getRequestCount());
    }

    @Test
    void multiAgentFormatterAlsoAppliesProvenanceIsolation() {
        OpenAIReasoningDetail detail = new OpenAIReasoningDetail();
        detail.setId("rs_1");
        detail.setType("reasoning.text");
        detail.setFormat("MiniMax-response-v1");
        detail.setText("thinking");

        Msg foreignToolTurn =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .name("assistant")
                        .metadata(
                                ModelProvenance.provenanceMetadata(
                                        "openai",
                                        "MiniMax-M3",
                                        ModelProvenance.endpointFingerprint(
                                                "https://gateway-a.example.com/v1")))
                        .content(
                                List.of(
                                        ThinkingBlock.builder()
                                                .thinking("thinking")
                                                .metadata(
                                                        Map.of(
                                                                ThinkingBlock
                                                                        .METADATA_REASONING_DETAILS,
                                                                List.of(detail)))
                                                .build(),
                                        ToolUseBlock.builder()
                                                .id("call_1")
                                                .name("search")
                                                .metadata(
                                                        Map.of(
                                                                ToolUseBlock
                                                                        .METADATA_THOUGHT_SIGNATURE,
                                                                "sig-1"))
                                                .build()))
                        .build();

        OpenAIMultiAgentFormatter multiFormatter = new OpenAIMultiAgentFormatter();
        GenerateOptions kimiOptions =
                GenerateOptions.builder()
                        .modelName("kimi-k2.8-preview")
                        .baseUrl("https://gateway-a.example.com/v1")
                        .build();
        List<OpenAIMessage> formatted =
                multiFormatter.format(List.of(foreignToolTurn), kimiOptions);
        assertEquals(1, formatted.size());
        assertNull(formatted.get(0).getReasoningDetails());
        assertEquals("thinking", formatted.get(0).getReasoningContent());
        assertNull(formatted.get(0).getToolCalls().get(0).getFunction().getThoughtSignature());

        // Foreign non-tool assistant turn merges back into AGENT_CONVERSATION instead of staying
        // split as TOOL_SEQUENCE
        Msg foreignTextTurn =
                assistantWithReasoning(
                        "MiniMax-M3",
                        ModelProvenance.endpointFingerprint("https://gateway-a.example.com/v1"),
                        detail,
                        "thinking",
                        "minimax text");
        List<OpenAIMessage> mergedConversation =
                multiFormatter.format(List.of(userMsg("hi"), foreignTextTurn), kimiOptions);
        assertEquals(1, mergedConversation.size());
        assertEquals("user", mergedConversation.get(0).getRole());
    }

    @Test
    void repairsInvalidEncryptedContentBodyAndStripsTopLevelToolCallSignature() throws Exception {
        OpenAIToolCall topLevelSigCall =
                OpenAIToolCall.builder()
                        .id("call_top")
                        .type("function")
                        .thoughtSignature("top-sig")
                        .function(OpenAIFunction.of("lookup", "{}"))
                        .build();
        OpenAIMessage original =
                OpenAIMessage.builder()
                        .role("assistant")
                        .content("")
                        .toolCalls(List.of(topLevelSigCall))
                        .build();
        assertTrue(OpenAIReasoningReplayPolicy.hasModelBoundReasoning(List.of(original)));
        List<OpenAIMessage> stripped =
                OpenAIReasoningReplayPolicy.copyWithoutModelBoundReasoning(List.of(original));
        assertNull(stripped.get(0).getToolCalls().get(0).getThoughtSignature());
        assertEquals("top-sig", original.getToolCalls().get(0).getThoughtSignature());

        // OpenAIClient passes errorCode=null on HTTP 400; body-level invalid_encrypted_content must
        // still trigger Layer 2 repair
        String baseUrl = mockServer.url("/v1").toString();
        String endpoint = ModelProvenance.endpointFingerprint(baseUrl, "/custom/chat");
        Msg turn1 =
                assistantWithReasoning(
                        "kimi-k2.8-preview",
                        endpoint,
                        reasoningDetail("rs_enc", "reasoning.encrypted", null, ""),
                        "prior",
                        "turn1");
        mockServer.enqueue(
                new MockResponse()
                        .setResponseCode(400)
                        .setHeader("Content-Type", "application/json")
                        .setBody(
                                "{\"error\":{\"code\":\"invalid_encrypted_content\","
                                        + "\"message\":\"Unable to process payload\"}}"));
        mockServer.enqueue(simpleSseAnswer("repaired encrypted"));

        OpenAIChatModel kimi =
                OpenAIChatModel.builder()
                        .apiKey("test-key")
                        .baseUrl(baseUrl)
                        .endpointPath("/custom/chat")
                        .modelName("kimi-k2.8-preview")
                        .stream(true)
                        .build();
        Msg turn2 = collectTurn(kimi, List.of(userMsg("q1"), turn1, userMsg("q2")));
        assertEquals("repaired encrypted", turn2.getTextContent());
        assertEquals(
                Boolean.TRUE, turn2.getMetadata().get(MessageMetadataKeys.REASONING_REPLAY_RESET));
        assertEquals(2, mockServer.getRequestCount());
    }

    private static OpenAIReasoningDetail reasoningDetail(
            String id, String type, String format, String text) {
        OpenAIReasoningDetail detail = new OpenAIReasoningDetail();
        detail.setId(id);
        detail.setType(type);
        detail.setFormat(format);
        detail.setText(text);
        return detail;
    }

    private static Msg assistantWithReasoning(
            String modelName,
            String endpoint,
            OpenAIReasoningDetail detail,
            String thinking,
            String text) {
        return Msg.builder()
                .role(MsgRole.ASSISTANT)
                .name("assistant")
                .metadata(ModelProvenance.provenanceMetadata("openai", modelName, endpoint))
                .content(
                        List.of(
                                ThinkingBlock.builder()
                                        .thinking(thinking)
                                        .metadata(
                                                Map.of(
                                                        ThinkingBlock.METADATA_REASONING_DETAILS,
                                                        List.of(detail)))
                                        .build(),
                                TextBlock.builder().text(text).build()))
                .build();
    }

    private static Msg userMsg(String text) {
        return Msg.builder()
                .role(MsgRole.USER)
                .name("user")
                .content(TextBlock.builder().text(text).build())
                .build();
    }

    private static Msg collectTurn(OpenAIChatModel model, List<Msg> messages) {
        ReasoningContext ctx = new ReasoningContext("assistant");
        List<ChatResponse> chunks = model.stream(messages, null, null).collectList().block();
        assertNotNull(chunks);
        for (ChatResponse chunk : chunks) {
            ctx.processChunk(chunk);
        }
        return ctx.buildFinalMessage();
    }

    private static Msg persistRoundTrip(Msg msg) {
        String json = JsonUtils.getJsonCodec().toJson(msg);
        return JsonUtils.getJsonCodec().fromJson(json, Msg.class);
    }

    private static MockResponse sseResponse(String payloadJson) {
        String compact = payloadJson.replace("\r", "").replace("\n", "");
        return new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody("data: " + compact + "\n\ndata: [DONE]\n\n");
    }

    private static MockResponse simpleSseAnswer(String text) {
        return sseResponse(
                "{\"id\":\"ok\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,"
                        + "\"delta\":{\"role\":\"assistant\",\"content\":\""
                        + text
                        + "\"},\"finish_reason\":\"stop\"}]}");
    }
}
