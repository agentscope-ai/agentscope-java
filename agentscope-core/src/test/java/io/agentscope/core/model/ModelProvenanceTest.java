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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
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
}
