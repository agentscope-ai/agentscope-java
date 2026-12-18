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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.core.type.TypeReference;
import io.agentscope.core.internal.PromptCacheMetadata;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultMessage;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.model.openai.compat.deepseek.DeepSeekFormatter;
import io.agentscope.extensions.model.openai.compat.glm.GLMFormatter;
import io.agentscope.extensions.model.openai.compat.kimi.KimiFormatter;
import io.agentscope.extensions.model.openai.compat.minimax.MiniMaxFormatter;
import io.agentscope.extensions.model.openai.dto.OpenAIMessage;
import io.agentscope.extensions.model.openai.dto.OpenAIToolCall;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Tests for content-block cache control in OpenAI-compatible formatters. */
class OpenAICacheControlTest {

    private static final Map<String, String> EPHEMERAL = Map.of("type", "ephemeral");

    private OpenAIChatFormatter formatter;

    @BeforeEach
    void setUp() {
        formatter = new OpenAIChatFormatter();
    }

    @Test
    void oneBatchHasOneCacheBoundaryEvenWhenItExpandsToMultipleToolMessages() {
        var options = GenerateOptions.builder().cacheControl(true).build();
        var batch =
                ToolResultMessage.builder()
                        .result("a", "lookup", "A")
                        .result("b", "lookup", "B")
                        .build();
        for (boolean enabled : List.of(true, false)) {
            var source = batch.withMetadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, enabled));
            for (var target : List.of(formatter, new OpenAIMultiAgentFormatter())) {
                var result = target.format(List.of(source), options);
                assertEquals(2, result.size());
                assertNoMarker(result.get(0));
                assertEquals(enabled ? 1 : 0, countMarkers(result));
                assertEquals(enabled, source.getMetadata().get(MessageMetadataKeys.CACHE_CONTROL));
            }
        }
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

        List<OpenAIMessage> result =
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

        List<OpenAIMessage> result = formatter.format(messages, null);

        assertEquals(2, result.size());
        assertNoMarker(result.get(0));
        assertNoMarker(result.get(1));
        assertTrue(result.get(0).getContent() instanceof String);
    }

    @Test
    @DisplayName("explicit true metadata is applied without the global option")
    void explicitTrueMetadata() {
        Msg msg = message(MsgRole.USER, "Important context", true);

        List<OpenAIMessage> result = formatter.format(List.of(msg), null);

        assertMarker(result.get(0), EPHEMERAL);
    }

    @Test
    @DisplayName("explicit false metadata blocks automatic marking without a serialized sentinel")
    void explicitFalseMetadata() {
        Msg system = message(MsgRole.SYSTEM, "Stable prompt", false);
        Msg user = message(MsgRole.USER, "Question");

        List<OpenAIMessage> result =
                formatter.format(
                        List.of(system, user),
                        GenerateOptions.builder().cacheControl(true).build());

        assertNoMarker(result.get(0));
        assertTrue(result.get(0).getContent() instanceof String);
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

        List<OpenAIMessage> result =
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
        OpenAIMultiAgentFormatter multiFormatter = new OpenAIMultiAgentFormatter();
        Msg system = message(MsgRole.SYSTEM, "Stable prompt", false);
        Msg user = message(MsgRole.USER, "Question", true);

        List<OpenAIMessage> result =
                multiFormatter.format(
                        List.of(system, user),
                        GenerateOptions.builder().cacheControl(true).build());

        assertNoMarker(result.get(0));
        assertMarker(result.get(1), EPHEMERAL);
    }

    @Test
    @DisplayName("multi-agent formatter lets false metadata block the merged final message")
    void multiAgentMergedFalseMetadata() {
        OpenAIMultiAgentFormatter multiFormatter = new OpenAIMultiAgentFormatter();
        Msg user = message(MsgRole.USER, "Do not cache", false);

        List<OpenAIMessage> result =
                multiFormatter.format(
                        List.of(user), GenerateOptions.builder().cacheControl(true).build());

        assertEquals(1, result.size());
        assertNoMarker(result.get(0));
    }

    @Test
    @DisplayName("harness tail exclusions fall back to the latest durable tool result")
    void harnessTailFallbackOnChatAndMultiAgent() {
        List<Msg> messages = harnessToolLayout();

        List<OpenAIMessage> chatResult =
                formatter.format(messages, GenerateOptions.builder().cacheControl(true).build());
        assertEquals(7, chatResult.size());
        assertMarker(chatResult.get(0), EPHEMERAL);
        assertNoMarker(chatResult.get(1));
        assertNoMarker(chatResult.get(2));
        assertNoMarker(chatResult.get(3));
        assertMarker(chatResult.get(4), EPHEMERAL);
        assertNoMarker(chatResult.get(5));
        assertNoMarker(chatResult.get(6));

        OpenAIMultiAgentFormatter multiFormatter = new OpenAIMultiAgentFormatter();
        List<OpenAIMessage> multiResult =
                multiFormatter.format(
                        messages, GenerateOptions.builder().cacheControl(true).build());
        // [0]=system, [1]=merged(skills, turn1), [2]=assistant(tool_use), [3]=tool(result),
        // [4]=merged(session-state, MEMORY.md, both CACHE_CONTROL=false)
        assertEquals(5, multiResult.size());
        assertMarker(multiResult.get(0), EPHEMERAL);
        assertMarker(multiResult.get(3), EPHEMERAL);
        assertNoMarker(multiResult.get(4));
    }

    @Test
    @DisplayName(
            "disabled cacheControl leaves harness tail layout unchanged across compat formatters")
    void disabledCacheControlProducesZeroChangesAcrossCompatFormatters() {
        List<Msg> messages = harnessToolLayout();
        List<OpenAIChatFormatter> formatters =
                List.of(
                        formatter,
                        new DeepSeekFormatter(),
                        new GLMFormatter(),
                        new KimiFormatter(),
                        new MiniMaxFormatter());

        for (OpenAIChatFormatter candidate : formatters) {
            for (GenerateOptions opts :
                    new GenerateOptions[] {
                        null, GenerateOptions.builder().cacheControl(false).build()
                    }) {
                List<OpenAIMessage> result = candidate.format(messages, opts);
                assertEquals(7, result.size());
                for (OpenAIMessage msg : result) {
                    assertNoMarker(msg);
                }
                assertTrue(result.get(0).getContent() instanceof String);
                assertTrue(result.get(4).getContent() instanceof String);
                assertTrue(result.get(5).getContent() instanceof String);
                assertTrue(result.get(6).getContent() instanceof String);
            }
        }
    }

    @Test
    @DisplayName("backward scan skips null-content assistant tool_calls and null-content system")
    void skipsNullContentMessagesWithoutThrowing() {
        OpenAIMessage nullSystem =
                OpenAIMessage.builder().role("system").content((String) null).build();
        OpenAIMessage realSystem = OpenAIMessage.builder().role("system").content("System").build();
        OpenAIMessage user = OpenAIMessage.builder().role("user").content("Turn 1").build();
        OpenAIMessage nullAssistant =
                OpenAIMessage.builder()
                        .role("assistant")
                        .content((String) null)
                        .toolCalls(List.of(new OpenAIToolCall()))
                        .build();
        OpenAIMessage trailingExcluded =
                OpenAIMessage.builder().role("user").content("Session state").build();

        List<OpenAIMessage> messages =
                List.of(nullSystem, realSystem, user, nullAssistant, trailingExcluded);
        List<Boolean> directives = new ArrayList<>();
        directives.add(null);
        directives.add(null);
        directives.add(null);
        directives.add(null);
        directives.add(Boolean.FALSE);

        OpenAIBaseFormatter.applyAutomaticCacheControl(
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

        List<OpenAIMessage> result =
                formatter.format(messages, GenerateOptions.builder().cacheControl(true).build());

        assertMarker(result.get(0), EPHEMERAL);
        assertNoMarker(result.get(1));
        assertMarker(result.get(2), EPHEMERAL);
        assertNoMarker(result.get(3));
    }

    @Test
    void preservesCacheBoundaryWithoutAToolSequence() {
        var multi = new OpenAIMultiAgentFormatter();
        Msg durable = message(MsgRole.USER, "Keep", true);
        Msg tail =
                message(MsgRole.USER, "Tail")
                        .withMetadata(
                                Map.of(
                                        MessageMetadataKeys.CACHE_CONTROL, false,
                                        PromptCacheMetadata.CACHE_CONTROL_PROJECTION, true));

        for (boolean automatic : new boolean[] {false, true}) {
            GenerateOptions options = GenerateOptions.builder().cacheControl(automatic).build();
            List<OpenAIMessage> result = multi.format(List.of(durable, tail), options);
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
        var multi = new OpenAIMultiAgentFormatter();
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
                countMarkers(new OpenAIMultiAgentFormatter().format(List.of(thinking), options)));
    }

    @Test
    @DisplayName(
            "multi-agent combines block breakpoints, automatic fallback, and harness tail"
                    + " exclusion")
    void multiAgentCombinesBlockBreakpointsAutomaticFallbackAndHarnessTailProjection() {
        var multi = new OpenAIMultiAgentFormatter();
        Msg sys = message(MsgRole.SYSTEM, "System instructions");
        Msg alice =
                Msg.builder()
                        .role(MsgRole.USER)
                        .name("Alice")
                        .textContent("Pinned block")
                        .metadata(Map.of(MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS, List.of(0)))
                        .build();
        Msg bob = Msg.builder().role(MsgRole.USER).name("Bob").textContent("Durable turn").build();
        Msg tail =
                message(MsgRole.USER, "<RUNTIME_STATE>session</RUNTIME_STATE>")
                        .withMetadata(
                                Map.of(
                                        MessageMetadataKeys.CACHE_CONTROL, false,
                                        PromptCacheMetadata.CACHE_CONTROL_PROJECTION, true));

        GenerateOptions options = GenerateOptions.builder().cacheControl(true).build();
        List<OpenAIMessage> result = multi.format(List.of(sys, alice, bob, tail), options);

        assertEquals(3, result.size());
        assertMarker(result.get(0), EPHEMERAL);
        Map<String, Object> mergedPayload = serialize(result.get(1));
        List<?> mergedParts = (List<?>) mergedPayload.get("content");
        assertEquals(2, mergedParts.size());
        Map<?, ?> alicePart = (Map<?, ?>) mergedParts.get(0);
        Map<?, ?> bobPart = (Map<?, ?>) mergedParts.get(1);
        assertEquals(EPHEMERAL, alicePart.get("cache_control"));
        assertFalse(alicePart.containsKey("prompt_cache_breakpoint"));
        assertEquals(EPHEMERAL, bobPart.get("cache_control"));
        assertFalse(bobPart.containsKey("prompt_cache_breakpoint"));
        assertNoMarker(result.get(2));

        List<OpenAIMessage> mutatedTailResult =
                multi.format(
                        List.of(
                                sys,
                                alice,
                                bob,
                                tail.withContent(
                                        List.of(
                                                TextBlock.builder()
                                                        .text(
                                                                "<RUNTIME_STATE>updated</RUNTIME_STATE>")
                                                        .build()))),
                        options);
        assertEquals(serialize(result.get(0)), serialize(mutatedTailResult.get(0)));
        assertEquals(serialize(result.get(1)), serialize(mutatedTailResult.get(1)));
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

    private static void assertMarker(OpenAIMessage message, Map<String, String> expected) {
        Map<String, Object> payload = serialize(message);
        assertFalse(payload.containsKey("cache_control"));
        assertTrue(payload.get("content") instanceof List<?>);
        List<?> content = (List<?>) payload.get("content");
        assertFalse(content.isEmpty());
        Map<?, ?> lastPart = (Map<?, ?>) content.get(content.size() - 1);
        assertEquals(expected, lastPart.get("cache_control"));
    }

    private static void assertNoMarker(OpenAIMessage message) {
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

    private static int countMarkers(List<OpenAIMessage> messages) {
        int count = 0;
        for (OpenAIMessage message : messages) {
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

    private static Map<String, Object> serialize(OpenAIMessage message) {
        return JsonUtils.getJsonCodec()
                .fromJson(
                        JsonUtils.getJsonCodec().toJson(message),
                        new TypeReference<Map<String, Object>>() {});
    }
}
