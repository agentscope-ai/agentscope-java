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
package io.agentscope.extensions.model.dashscope.formatter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.core.type.TypeReference;
import io.agentscope.core.internal.PromptCacheMetadata;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.FileIdSource;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.PromptCacheConfig;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.model.dashscope.dto.DashScopeMessage;
import io.agentscope.extensions.model.dashscope.dto.DashScopeParameters;
import io.agentscope.extensions.model.dashscope.dto.DashScopeToolCall;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Tests for content-block cache control in DashScope formatters. */
class DashScopeCacheControlTest {

    private static final Map<String, String> EPHEMERAL = Map.of("type", "ephemeral");

    private DashScopeChatFormatter formatter;

    @BeforeEach
    void setUp() {
        formatter = new DashScopeChatFormatter();
    }

    @Test
    @DisplayName("automatic strategy marks system messages and the final message")
    void automaticStrategy() {
        List<Msg> messages =
                List.of(
                        message(MsgRole.SYSTEM, "You are helpful."),
                        message(MsgRole.USER, "Hello"),
                        message(MsgRole.ASSISTANT, "Hi"),
                        message(MsgRole.USER, "Question"));

        List<DashScopeMessage> result =
                formatter.format(messages, GenerateOptions.builder().cacheControl(true).build());

        assertEquals(4, result.size());
        assertMarker(result.get(0), EPHEMERAL);
        assertNoMarker(result.get(1));
        assertNoMarker(result.get(2));
        assertMarker(result.get(3), EPHEMERAL);
    }

    @Test
    @DisplayName("automatic strategy is disabled unless cacheControl is true")
    void automaticStrategyDisabled() {
        List<Msg> messages =
                List.of(
                        message(MsgRole.SYSTEM, "You are helpful."),
                        message(MsgRole.USER, "Question"));

        List<DashScopeMessage> result = formatter.format(messages, null);

        assertEquals(2, result.size());
        assertNoMarker(result.get(0));
        assertNoMarker(result.get(1));
        assertTrue(result.get(0).getContent() instanceof String);
    }

    @Test
    @DisplayName("explicit true metadata is applied without the global option")
    void explicitTrueMetadata() {
        Msg msg = message(MsgRole.USER, "Important context", true);

        List<DashScopeMessage> result = formatter.format(List.of(msg), null);

        assertMarker(result.get(0), EPHEMERAL);
    }

    @Test
    @DisplayName("explicit false metadata blocks automatic marking without a serialized sentinel")
    void explicitFalseMetadata() {
        Msg system = message(MsgRole.SYSTEM, "Stable prompt", false);
        Msg user = message(MsgRole.USER, "Question");

        List<DashScopeMessage> result =
                formatter.format(
                        List.of(system, user),
                        GenerateOptions.builder().cacheControl(true).build());

        assertNoMarker(result.get(0));
        assertTrue(result.get(0).getContent() instanceof String);
        assertMarker(result.get(1), EPHEMERAL);
    }

    @Test
    @DisplayName("multimodal formatting applies the same strategy")
    void multimodalStrategy() {
        List<Msg> messages =
                List.of(
                        message(MsgRole.SYSTEM, "You are helpful."),
                        message(MsgRole.USER, "Question"));

        List<DashScopeMessage> result =
                formatter.formatMultiModal(
                        messages, GenerateOptions.builder().cacheControl(true).build());

        assertMarker(result.get(0), EPHEMERAL);
        assertMarker(result.get(1), EPHEMERAL);
    }

    @Test
    @DisplayName("automatic strategy respects the provider four-marker limit")
    void markerLimit() {
        List<Msg> messages = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            messages.add(message(MsgRole.SYSTEM, "System " + i));
        }
        messages.add(message(MsgRole.USER, "Question"));

        List<DashScopeMessage> result =
                formatter.format(messages, GenerateOptions.builder().cacheControl(true).build());

        assertEquals(4, countMarkers(result));
        assertMarker(result.get(2), EPHEMERAL);
        assertNoMarker(result.get(3));
        assertNoMarker(result.get(4));
        assertMarker(result.get(5), EPHEMERAL);
    }

    @Test
    @DisplayName("multi-agent formatter preserves explicit directives")
    void multiAgentDirectives() {
        DashScopeMultiAgentFormatter multiFormatter = new DashScopeMultiAgentFormatter();
        Msg system = message(MsgRole.SYSTEM, "Stable prompt", false);
        Msg user = message(MsgRole.USER, "Question", true);

        List<DashScopeMessage> result =
                multiFormatter.format(
                        List.of(system, user),
                        GenerateOptions.builder().cacheControl(true).build());

        assertNoMarker(result.get(0));
        assertMarker(result.get(1), EPHEMERAL);
    }

    @Test
    @DisplayName("multi-agent formatter lets false metadata block the merged final message")
    void multiAgentMergedFalseMetadata() {
        DashScopeMultiAgentFormatter multiFormatter = new DashScopeMultiAgentFormatter();
        Msg user = message(MsgRole.USER, "Do not cache", false);

        List<DashScopeMessage> result =
                multiFormatter.format(
                        List.of(user), GenerateOptions.builder().cacheControl(true).build());

        assertEquals(1, result.size());
        assertNoMarker(result.get(0));
    }

    @Test
    @DisplayName("DashScope native applyOptions rejects non-empty PromptCacheConfig fail-fast")
    void rejectsQwen4ExplicitPromptCacheConfig() {
        DashScopeToolsHelper toolsHelper = new DashScopeToolsHelper();
        DashScopeParameters params = new DashScopeParameters();
        GenerateOptions options =
                GenerateOptions.builder().promptCache(PromptCacheConfig.autoCache()).build();

        IllegalArgumentException ex =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> toolsHelper.applyOptions(params, options, null));
        assertTrue(ex.getMessage().contains("OpenAI Chat Completions"));
        assertTrue(ex.getMessage().contains("OpenAI Responses"));
        assertTrue(ex.getMessage().contains("Anthropic"));

        // Empty PromptCacheConfig remains a no-op
        toolsHelper.applyOptions(
                params,
                GenerateOptions.builder().promptCache(PromptCacheConfig.builder().build()).build(),
                null);
    }

    @Test
    @DisplayName("harness tail exclusions fall back to the latest durable tool result")
    void harnessTailFallbackOnChatMultimodalAndMultiAgent() {
        List<Msg> messages = harnessToolLayout();

        List<DashScopeMessage> chatResult =
                formatter.format(messages, GenerateOptions.builder().cacheControl(true).build());
        assertEquals(7, chatResult.size());
        assertMarker(chatResult.get(0), EPHEMERAL);
        assertNoMarker(chatResult.get(1));
        assertNoMarker(chatResult.get(2));
        assertNoMarker(chatResult.get(3));
        assertMarker(chatResult.get(4), EPHEMERAL);
        assertNoMarker(chatResult.get(5));
        assertNoMarker(chatResult.get(6));

        List<DashScopeMessage> multimodalResult =
                formatter.formatMultiModal(
                        messages, GenerateOptions.builder().cacheControl(true).build());
        assertEquals(7, multimodalResult.size());
        assertMarker(multimodalResult.get(0), EPHEMERAL);
        assertMarker(multimodalResult.get(4), EPHEMERAL);
        assertNoMarker(multimodalResult.get(5));
        assertNoMarker(multimodalResult.get(6));

        DashScopeMultiAgentFormatter multiFormatter = new DashScopeMultiAgentFormatter();
        List<DashScopeMessage> multiResult =
                multiFormatter.format(
                        messages, GenerateOptions.builder().cacheControl(true).build());
        assertMarker(multiResult.get(0), EPHEMERAL);
        // [0]=system, [1]=merged(skills, turn1), [2]=assistant(tool_use), [3]=tool(result),
        // [4]=merged(session-state, MEMORY.md, both CACHE_CONTROL=false)
        assertEquals(5, multiResult.size());
        assertMarker(multiResult.get(3), EPHEMERAL);
        assertNoMarker(multiResult.get(4));
    }

    @Test
    @DisplayName("disabled cacheControl leaves harness tail layout unchanged with string content")
    void harnessTailDisabledLeavesWireUnchanged() {
        List<Msg> messages = harnessToolLayout();

        for (GenerateOptions opts :
                new GenerateOptions[] {
                    null, GenerateOptions.builder().cacheControl(false).build()
                }) {
            List<DashScopeMessage> result = formatter.format(messages, opts);
            assertEquals(7, result.size());
            for (DashScopeMessage msg : result) {
                assertNoMarker(msg);
            }
            assertTrue(result.get(0).getContent() instanceof String);
            assertTrue(result.get(4).getContent() instanceof String);
            assertTrue(result.get(5).getContent() instanceof String);
            assertTrue(result.get(6).getContent() instanceof String);
        }
    }

    @Test
    @DisplayName("backward scan skips null-content assistant tool_calls and null-content system")
    void skipsNullContentMessagesWithoutThrowing() {
        DashScopeMessage nullSystem =
                DashScopeMessage.builder().role("system").content((String) null).build();
        DashScopeMessage realSystem =
                DashScopeMessage.builder().role("system").content("System").build();
        DashScopeMessage user = DashScopeMessage.builder().role("user").content("Turn 1").build();
        DashScopeMessage nullAssistant =
                DashScopeMessage.builder()
                        .role("assistant")
                        .content((String) null)
                        .toolCalls(List.of(new DashScopeToolCall()))
                        .build();
        DashScopeMessage trailingExcluded =
                DashScopeMessage.builder().role("user").content("Session state").build();

        List<DashScopeMessage> messages =
                List.of(nullSystem, realSystem, user, nullAssistant, trailingExcluded);
        List<Boolean> directives = new ArrayList<>();
        directives.add(null);
        directives.add(null);
        directives.add(null);
        directives.add(null);
        directives.add(Boolean.FALSE);

        DashScopeChatFormatter.applyAutomaticCacheControl(
                messages, directives, GenerateOptions.builder().cacheControl(true).build());

        assertNoMarker(nullSystem);
        assertMarker(realSystem, EPHEMERAL);
        assertMarker(user, EPHEMERAL);
        assertNoMarker(nullAssistant);
        assertNoMarker(trailingExcluded);
    }

    @Test
    @DisplayName("explicit true on durable tail stops backward scan before earlier messages")
    void explicitTrueStopsBackwardScan() {
        List<Msg> messages =
                List.of(
                        message(MsgRole.SYSTEM, "System"),
                        message(MsgRole.USER, "Earlier"),
                        message(MsgRole.USER, "Durable tail", true),
                        message(MsgRole.USER, "Session state", false));

        List<DashScopeMessage> result =
                formatter.format(messages, GenerateOptions.builder().cacheControl(true).build());

        assertMarker(result.get(0), EPHEMERAL);
        assertNoMarker(result.get(1));
        assertMarker(result.get(2), EPHEMERAL);
        assertNoMarker(result.get(3));
    }

    @Test
    @DisplayName("fileid document injection keeps injected system unmarked with tail exclusion")
    void fileIdDocumentInjectionWithTrailingExclusion() {
        Msg system = message(MsgRole.SYSTEM, "System");
        Msg docTurn =
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(
                                TextBlock.builder().text("Read doc").build(),
                                DocumentBlock.builder()
                                        .source(
                                                FileIdSource.builder()
                                                        .provider("dashscope")
                                                        .fileId("file-123")
                                                        .build())
                                        .build())
                        .build();
        Msg tailState = message(MsgRole.USER, "Session state", false);

        List<DashScopeMessage> result =
                formatter.format(
                        List.of(system, docTurn, tailState),
                        GenerateOptions.builder().cacheControl(true).build());

        // [0]=System, [1]=injected fileid:// system (false), [2]=docTurn, [3]=tailState (false)
        assertEquals(4, result.size());
        assertMarker(result.get(0), EPHEMERAL);
        assertNoMarker(result.get(1));
        assertMarker(result.get(2), EPHEMERAL);
        assertNoMarker(result.get(3));
    }

    @Test
    void preservesCacheBoundaryWithoutAToolSequence() {
        var multi = new DashScopeMultiAgentFormatter();
        Msg durable = message(MsgRole.USER, "Keep", true);
        Msg tail =
                message(MsgRole.USER, "Tail")
                        .withMetadata(
                                Map.of(
                                        MessageMetadataKeys.CACHE_CONTROL, false,
                                        PromptCacheMetadata.CACHE_CONTROL_PROJECTION, true));

        for (boolean automatic : new boolean[] {false, true}) {
            GenerateOptions options = GenerateOptions.builder().cacheControl(automatic).build();
            List<DashScopeMessage> result = multi.format(List.of(durable, tail), options);
            assertEquals(2, result.size());
            assertMarker(result.get(0), EPHEMERAL);
            assertNoMarker(result.get(1));
            assertEquals(
                    serialize(result.get(0)),
                    serialize(
                            multi.format(
                                            List.of(
                                                    durable,
                                                    tail.withContent(
                                                            List.of(
                                                                    TextBlock.builder()
                                                                            .text("Updated tail")
                                                                            .build()))),
                                            options)
                                    .get(0)));
        }
        assertEquals(1, multi.format(List.of(message(MsgRole.USER, "Keep"), tail)).size());
    }

    @Test
    void explicitSystemMarkerDoesNotSplitConversationWithAutomaticCachingOff() {
        var multi = new DashScopeMultiAgentFormatter();
        Msg tail =
                message(MsgRole.USER, "Tail")
                        .withMetadata(
                                Map.of(
                                        MessageMetadataKeys.CACHE_CONTROL, false,
                                        PromptCacheMetadata.CACHE_CONTROL_PROJECTION, true));
        var result =
                multi.format(
                        List.of(
                                message(MsgRole.SYSTEM, "System", true),
                                message(MsgRole.USER, "Keep"),
                                tail),
                        GenerateOptions.builder().cacheControl(false).build());
        assertEquals(2, result.size());
        assertMarker(result.get(0), EPHEMERAL);
        assertNoMarker(result.get(1));
    }

    @Test
    void skipsThinkingOnlySourceMessageEvenWithExplicitTrue() {
        Msg thinking =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(
                                ThinkingBlock.builder().thinking("reasoning").build(),
                                TextBlock.builder().text("").build())
                        .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true))
                        .build();
        List<Msg> messages =
                List.of(
                        message(MsgRole.USER, "Keep"),
                        thinking,
                        message(MsgRole.USER, "Tail", false));
        GenerateOptions options = GenerateOptions.builder().cacheControl(true).build();
        var result = formatter.format(messages, options);
        assertMarker(result.get(0), EPHEMERAL);
        assertNoMarker(result.get(1));
        assertNoMarker(result.get(2));
        assertEquals(
                0,
                countMarkers(
                        new DashScopeMultiAgentFormatter().format(List.of(thinking), options)));
        var multimodal = formatter.formatMultiModal(messages, options);
        assertMarker(multimodal.get(0), EPHEMERAL);
        assertNoMarker(multimodal.get(1));
    }

    private static List<Msg> harnessToolLayout() {
        return List.of(
                message(MsgRole.SYSTEM, "System instructions"),
                message(MsgRole.USER, "<available_skills>skill-a</available_skills>"),
                message(MsgRole.USER, "Check weather"),
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(
                                ToolUseBlock.builder()
                                        .id("call_1")
                                        .name("weather")
                                        .input(Map.of("city", "HZ"))
                                        .build())
                        .build(),
                Msg.builder()
                        .role(MsgRole.TOOL)
                        .content(
                                ToolResultBlock.of(
                                        "call_1",
                                        "weather",
                                        TextBlock.builder().text("Sunny").build()))
                        .build(),
                message(MsgRole.USER, "<RUNTIME_STATE>session</RUNTIME_STATE>", false),
                message(MsgRole.USER, "<HARNESS_CONTEXT>MEMORY.md</HARNESS_CONTEXT>", false));
    }

    private static Msg message(MsgRole role, String text) {
        return message(role, text, null);
    }

    private static Msg message(MsgRole role, String text, Boolean cacheControl) {
        Map<String, Object> metadata = new HashMap<>();
        if (cacheControl != null) {
            metadata.put(MessageMetadataKeys.CACHE_CONTROL, cacheControl);
        }
        return Msg.builder().role(role).textContent(text).metadata(metadata).build();
    }

    private static void assertMarker(DashScopeMessage message, Map<String, String> expected) {
        Map<String, Object> payload = serialize(message);
        assertFalse(payload.containsKey("cache_control"));
        assertTrue(payload.get("content") instanceof List<?>);
        List<?> content = (List<?>) payload.get("content");
        assertFalse(content.isEmpty());
        Map<?, ?> lastPart = (Map<?, ?>) content.get(content.size() - 1);
        assertEquals(expected, lastPart.get("cache_control"));
    }

    private static void assertNoMarker(DashScopeMessage message) {
        Map<String, Object> payload = serialize(message);
        assertFalse(payload.containsKey("cache_control"));
        Object content = payload.get("content");
        if (content instanceof List<?> parts) {
            for (Object part : parts) {
                if (part instanceof Map<?, ?> partMap) {
                    assertFalse(partMap.containsKey("cache_control"));
                }
            }
        }
    }

    private static int countMarkers(List<DashScopeMessage> messages) {
        int count = 0;
        for (DashScopeMessage message : messages) {
            Map<String, Object> payload = serialize(message);
            if (payload.get("content") instanceof List<?> parts) {
                for (Object part : parts) {
                    if (part instanceof Map<?, ?> partMap && partMap.containsKey("cache_control")) {
                        count++;
                        break;
                    }
                }
            }
        }
        return count;
    }

    private static Map<String, Object> serialize(DashScopeMessage message) {
        return JsonUtils.getJsonCodec()
                .fromJson(
                        JsonUtils.getJsonCodec().toJson(message),
                        new TypeReference<Map<String, Object>>() {});
    }
}
