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
package io.agentscope.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultMessage;
import io.agentscope.core.message.ToolUseBlock;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

class ModelProvenanceTest {

    @Test
    void endpointFingerprintNormalizesUrlAndStripsSecrets() {
        assertNull(ModelProvenance.endpointFingerprint(null));
        assertNull(ModelProvenance.endpointFingerprint("   "));

        String plain = ModelProvenance.endpointFingerprint("https://gateway-a.example.com:8443/v1");
        String withSlashAndQuery =
                ModelProvenance.endpointFingerprint(
                        "HTTPS://user:secret@gateway-a.example.com:8443/v1/?api_key=sk-leak#frag");
        String differentHost =
                ModelProvenance.endpointFingerprint("https://gateway-b.example.com/v1");
        String withPathA =
                ModelProvenance.endpointFingerprint(
                        "https://gateway-a.example.com:8443/v1", "/chat/completions");
        String withPathB =
                ModelProvenance.endpointFingerprint(
                        "https://gateway-a.example.com:8443/v1", "/alt/chat/completions");

        assertNotNull(plain);
        assertEquals(16, plain.length());
        assertEquals(plain, withSlashAndQuery);
        assertEquals(
                plain,
                ModelProvenance.endpointFingerprint("https://gateway-a.example.com:8443/v1", "  "));
        assertNotEquals(plain, differentHost);
        assertNotEquals(withPathA, withPathB);
        assertEquals(
                withPathA,
                ModelProvenance.endpointFingerprint(
                        "https://gateway-a.example.com:8443/v1/", "chat/completions/?v=1"));
        assertFalse(plain.contains("gateway-a"));
        assertFalse(plain.contains("secret"));
    }

    @Test
    void matchesRequiresExactProviderModelAndEndpoint() {
        String endpoint = ModelProvenance.endpointFingerprint("https://gateway-a.example.com/v1");
        Msg tagged =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(TextBlock.builder().text("ok").build())
                        .metadata(
                                ModelProvenance.provenanceMetadata(
                                        "openai", "MiniMax-M3", endpoint))
                        .build();
        Msg legacy =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(TextBlock.builder().text("legacy").build())
                        .build();

        assertTrue(ModelProvenance.matches(tagged, "openai", "MiniMax-M3", endpoint));
        assertTrue(ModelProvenance.matches(tagged, "OPENAI", "minimax-m3", endpoint));
        assertFalse(ModelProvenance.matches(tagged, "openai", "kimi-k2.8-preview", endpoint));
        assertFalse(ModelProvenance.matches(tagged, "anthropic", "MiniMax-M3", endpoint));
        assertFalse(
                ModelProvenance.matches(
                        tagged,
                        "openai",
                        "MiniMax-M3",
                        ModelProvenance.endpointFingerprint("https://api.minimaxi.com/v1")));
        assertFalse(ModelProvenance.matches(tagged, "openai", "MiniMax-M3", null));
        assertFalse(ModelProvenance.matches(legacy, "openai", "MiniMax-M3", endpoint));
    }

    @Test
    void lastReasoningReplayResetIndexFindsLatestMarkedAssistant() {
        Msg userMarked =
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(TextBlock.builder().text("u").build())
                        .metadata(Map.of(MessageMetadataKeys.REASONING_REPLAY_RESET, Boolean.TRUE))
                        .build();
        Msg firstReset =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(TextBlock.builder().text("a1").build())
                        .metadata(Map.of(MessageMetadataKeys.REASONING_REPLAY_RESET, Boolean.TRUE))
                        .build();
        Msg secondReset =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(TextBlock.builder().text("a2").build())
                        .metadata(Map.of(MessageMetadataKeys.REASONING_REPLAY_RESET, Boolean.TRUE))
                        .build();
        Msg normal =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(TextBlock.builder().text("a3").build())
                        .build();

        assertEquals(-1, ModelProvenance.lastReasoningReplayResetIndex(List.of(userMarked)));
        assertEquals(
                2,
                ModelProvenance.lastReasoningReplayResetIndex(
                        List.of(userMarked, firstReset, secondReset, normal)));
    }

    @Test
    void chatModelBaseStampsProvenanceOnlyWhenProviderDeclared() {
        ChatModelBase untaggedModel =
                new ChatModelBase() {
                    @Override
                    public String getModelName() {
                        return "stub-model";
                    }

                    @Override
                    protected Flux<ChatResponse> doStream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.just(
                                ChatResponse.builder()
                                        .id("r1")
                                        .content(List.of(TextBlock.builder().text("hi").build()))
                                        .build());
                    }
                };
        ChatResponse untagged = untaggedModel.stream(List.of(), null, null).blockFirst();
        assertNotNull(untagged);
        assertNull(untagged.getMetadata());

        String endpoint = ModelProvenance.endpointFingerprint("https://gateway-a.example.com/v1");
        ChatModelBase providerModel =
                new ChatModelBase() {
                    @Override
                    public String getModelName() {
                        return "default-model";
                    }

                    @Override
                    protected String getProviderName() {
                        return "openai";
                    }

                    @Override
                    protected String getEndpointFingerprint(GenerateOptions options) {
                        return endpoint;
                    }

                    @Override
                    protected Flux<ChatResponse> doStream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.just(
                                ChatResponse.builder()
                                        .id("r2")
                                        .content(List.of(TextBlock.builder().text("hi").build()))
                                        .metadata(Map.of("existing", "keep"))
                                        .build());
                    }
                };
        GenerateOptions override = GenerateOptions.builder().modelName("kimi-k2.8-preview").build();
        ChatResponse tagged = providerModel.stream(List.of(), null, override).blockFirst();
        assertNotNull(tagged);
        assertEquals("keep", tagged.getMetadata().get("existing"));
        assertEquals("openai", tagged.getMetadata().get(MessageMetadataKeys.MODEL_PROVIDER));
        assertEquals("kimi-k2.8-preview", tagged.getMetadata().get(MessageMetadataKeys.MODEL_NAME));
        assertEquals(endpoint, tagged.getMetadata().get(MessageMetadataKeys.MODEL_ENDPOINT));
    }

    @Test
    void hasProvenanceDetectsAnyRecordedProvenanceKey() {
        Msg untagged =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(TextBlock.builder().text("legacy").build())
                        .build();
        Msg partialModel =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(TextBlock.builder().text("partial").build())
                        .metadata(Map.of(MessageMetadataKeys.MODEL_NAME, "gemini-3-pro"))
                        .build();
        Msg partialProvider =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(TextBlock.builder().text("partial").build())
                        .metadata(Map.of(MessageMetadataKeys.MODEL_PROVIDER, "anthropic"))
                        .build();

        assertFalse(ModelProvenance.hasProvenance(null));
        assertFalse(ModelProvenance.hasProvenance(untagged));
        assertTrue(ModelProvenance.hasProvenance(partialModel));
        assertTrue(ModelProvenance.hasProvenance(partialProvider));
    }

    @Test
    void backfillPendingToolCallProvenanceTargetsOnlyActiveUntaggedSignedCalls() {
        String endpoint = ModelProvenance.endpointFingerprint("https://openrouter.ai/api/v1");
        Msg oldUser =
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(TextBlock.builder().text("earlier turn").build())
                        .build();
        AssistantMessage completedOldSignedCall =
                AssistantMessage.builder()
                        .id("old-call-msg")
                        .name("assistant")
                        .content(
                                List.of(
                                        ToolUseBlock.builder()
                                                .id("call_old")
                                                .name("lookup")
                                                .metadata(
                                                        Map.of(
                                                                ToolUseBlock
                                                                        .METADATA_THOUGHT_SIGNATURE,
                                                                "sig-old"))
                                                .build()))
                        .build();
        Msg completedOldToolResult =
                ToolResultMessage.builder()
                        .result(
                                ToolResultBlock.of(
                                        "call_old",
                                        "lookup",
                                        TextBlock.builder().text("old").build()))
                        .build();
        AssistantMessage completedOldAnswer =
                AssistantMessage.builder().textContent("old done").build();

        Msg activeUser =
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(TextBlock.builder().text("current turn").build())
                        .build();
        ChatUsage usage = ChatUsage.builder().inputTokens(10).outputTokens(5).build();
        AssistantMessage pendingSignedCall =
                AssistantMessage.builder()
                        .id("pending-call-msg")
                        .name("assistant")
                        .timestamp("2026-12-01 10:00:00.000")
                        .usage(usage)
                        .metadata(Map.of("custom", "keep"))
                        .content(
                                List.of(
                                        ToolUseBlock.builder()
                                                .id("call_1")
                                                .name("weather")
                                                .metadata(
                                                        Map.of(
                                                                ToolUseBlock
                                                                        .METADATA_THOUGHT_SIGNATURE,
                                                                "sig-1"
                                                                        .getBytes(
                                                                                StandardCharsets
                                                                                        .UTF_8)))
                                                .build()))
                        .build();
        Msg activeToolResult =
                ToolResultMessage.builder()
                        .result(
                                ToolResultBlock.of(
                                        "call_1",
                                        "weather",
                                        TextBlock.builder().text("sunny").build()))
                        .build();
        Msg syntheticReminder =
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(TextBlock.builder().text("continue").build())
                        .metadata(Map.of(Msg.METADATA_SYNTHETIC, Boolean.TRUE))
                        .build();

        List<Msg> activeHistory =
                List.of(
                        oldUser,
                        completedOldSignedCall,
                        completedOldToolResult,
                        completedOldAnswer,
                        activeUser,
                        pendingSignedCall,
                        activeToolResult,
                        syntheticReminder);

        List<Msg> backfilled =
                ModelProvenance.backfillPendingToolCallProvenance(
                        activeHistory, "openai", "google/gemini-3-pro", endpoint);

        assertNotSame(activeHistory, backfilled);
        // Earlier completed turn remains untagged
        assertSame(completedOldSignedCall, backfilled.get(1));
        assertFalse(ModelProvenance.hasProvenance(backfilled.get(1)));
        // Active pending signed call is copied with provenance while preserving AssistantMessage
        Msg upgraded = backfilled.get(5);
        assertInstanceOf(AssistantMessage.class, upgraded);
        assertNotSame(pendingSignedCall, upgraded);
        assertEquals("pending-call-msg", upgraded.getId());
        assertEquals("2026-12-01 10:00:00.000", upgraded.getTimestamp());
        assertEquals(usage, upgraded.getUsage());
        assertEquals("keep", upgraded.getMetadata().get("custom"));
        assertTrue(ModelProvenance.matches(upgraded, "openai", "google/gemini-3-pro", endpoint));
        assertFalse(ModelProvenance.matches(upgraded, "openai", "kimi-k2.8-preview", endpoint));
        // Original persisted message is never mutated
        assertFalse(ModelProvenance.hasProvenance(pendingSignedCall));

        // Multi-step active tool loop: tagged follow-up tool call keeps its own provenance while
        // the earlier untagged call in the same user turn is still backfilled
        AssistantMessage taggedSecondCall =
                AssistantMessage.builder()
                        .metadata(
                                ModelProvenance.provenanceMetadata(
                                        "openai", "google/gemini-3-pro", endpoint))
                        .content(
                                List.of(
                                        ToolUseBlock.builder()
                                                .id("call_2")
                                                .name("book")
                                                .metadata(
                                                        Map.of(
                                                                ToolUseBlock
                                                                        .METADATA_THOUGHT_SIGNATURE,
                                                                "sig-2"))
                                                .build()))
                        .build();
        Msg secondToolResult =
                ToolResultMessage.builder()
                        .result(
                                ToolResultBlock.of(
                                        "call_2", "book", TextBlock.builder().text("ok").build()))
                        .build();
        List<Msg> multiStep =
                List.of(
                        activeUser,
                        pendingSignedCall,
                        activeToolResult,
                        taggedSecondCall,
                        secondToolResult);
        List<Msg> multiStepBackfilled =
                ModelProvenance.backfillPendingToolCallProvenance(
                        multiStep, "openai", "google/gemini-3-pro", endpoint);
        assertTrue(
                ModelProvenance.matches(
                        multiStepBackfilled.get(1), "openai", "google/gemini-3-pro", endpoint));
        assertSame(taggedSecondCall, multiStepBackfilled.get(3));

        // Reset boundary prevents backfilling anything before the latest reset marker
        AssistantMessage resetSecondCall =
                AssistantMessage.builder()
                        .metadata(Map.of(MessageMetadataKeys.REASONING_REPLAY_RESET, Boolean.TRUE))
                        .content(
                                List.of(
                                        ToolUseBlock.builder()
                                                .id("call_reset")
                                                .name("book")
                                                .build()))
                        .build();
        List<Msg> resetHistory =
                List.of(activeUser, pendingSignedCall, activeToolResult, resetSecondCall);
        assertSame(
                resetHistory,
                ModelProvenance.backfillPendingToolCallProvenance(
                        resetHistory, "openai", "google/gemini-3-pro", endpoint));

        // Completed turn or newer real USER turn returns original list untouched
        List<Msg> finished =
                List.of(
                        activeUser,
                        pendingSignedCall,
                        activeToolResult,
                        AssistantMessage.builder().textContent("all done").build());
        assertSame(
                finished,
                ModelProvenance.backfillPendingToolCallProvenance(
                        finished, "openai", "google/gemini-3-pro", endpoint));

        List<Msg> abandonedByNewUser =
                List.of(
                        activeUser,
                        pendingSignedCall,
                        Msg.builder()
                                .role(MsgRole.USER)
                                .content(TextBlock.builder().text("new question").build())
                                .build());
        assertSame(
                abandonedByNewUser,
                ModelProvenance.backfillPendingToolCallProvenance(
                        abandonedByNewUser, "openai", "google/gemini-3-pro", endpoint));

        // Unsigned tool call or partially tagged assistant call is untouched
        Msg unsignedToolCall =
                AssistantMessage.builder()
                        .content(List.of(ToolUseBlock.builder().id("c").name("fn").build()))
                        .build();
        List<Msg> unsignedHistory = List.of(activeUser, unsignedToolCall, activeToolResult);
        assertSame(
                unsignedHistory,
                ModelProvenance.backfillPendingToolCallProvenance(
                        unsignedHistory, "openai", "google/gemini-3-pro", endpoint));

        Msg partiallyTagged =
                AssistantMessage.builder()
                        .metadata(Map.of(MessageMetadataKeys.MODEL_NAME, "other-model"))
                        .content(
                                List.of(
                                        ThinkingBlock.builder()
                                                .thinking("t")
                                                .metadata(
                                                        Map.of(
                                                                ThinkingBlock
                                                                        .METADATA_REASONING_DETAILS,
                                                                List.of(
                                                                        Map.of(
                                                                                "type",
                                                                                "reasoning.text"))))
                                                .build(),
                                        ToolUseBlock.builder().id("c").name("fn").build()))
                        .build();
        List<Msg> partialHistory = List.of(activeUser, partiallyTagged, activeToolResult);
        assertSame(
                partialHistory,
                ModelProvenance.backfillPendingToolCallProvenance(
                        partialHistory, "openai", "google/gemini-3-pro", endpoint));
    }
}
