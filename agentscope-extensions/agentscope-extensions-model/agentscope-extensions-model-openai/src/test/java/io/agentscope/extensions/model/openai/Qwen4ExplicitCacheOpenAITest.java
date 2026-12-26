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
package io.agentscope.extensions.model.openai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.core.type.TypeReference;
import io.agentscope.core.internal.PromptCacheMetadata;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.PromptCacheConfig;
import io.agentscope.core.model.PromptCacheTtl;
import io.agentscope.core.model.transport.HttpRequest;
import io.agentscope.core.model.transport.HttpResponse;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.model.openai.dto.OpenAIMessage;
import io.agentscope.extensions.model.openai.dto.OpenAIRequest;
import io.agentscope.extensions.model.openai.dto.OpenAIResponse;
import io.agentscope.extensions.model.openai.dto.OpenAIStreamOptions;
import io.agentscope.extensions.model.openai.formatter.OpenAIChatFormatter;
import io.agentscope.extensions.model.openai.formatter.OpenAIMultiAgentFormatter;
import io.agentscope.extensions.model.openai.formatter.OpenAIResponseParser;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

/** Tests for Qwen4 explicit input prefix caching on OpenAI-compatible Chat Completions. */
class Qwen4ExplicitCacheOpenAITest {

    private final OpenAIChatFormatter formatter = new OpenAIChatFormatter();
    private final OpenAIMultiAgentFormatter multiFormatter = new OpenAIMultiAgentFormatter();
    private final OpenAIResponseParser parser = new OpenAIResponseParser();

    @Test
    @DisplayName("Default request without promptCache keeps string content and omits cache options")
    void defaultRequestUnchanged() {
        List<Msg> messages =
                List.of(
                        Msg.builder().role(MsgRole.SYSTEM).textContent("System prompt").build(),
                        Msg.builder().role(MsgRole.USER).textContent("Question").build());

        List<OpenAIMessage> formatted =
                formatter.format(messages, GenerateOptions.builder().build());
        OpenAIRequest req = OpenAIRequest.builder().model("qwen4-max").messages(formatted).build();
        formatter.applyOptions(req, GenerateOptions.builder().build(), null);

        Map<String, Object> json = toMap(req);
        assertFalse(json.containsKey("prompt_cache_options"));
        List<?> wireMsgs = (List<?>) json.get("messages");
        assertTrue(((Map<?, ?>) wireMsgs.get(0)).get("content") instanceof String);
        assertTrue(((Map<?, ?>) wireMsgs.get(1)).get("content") instanceof String);
    }

    @Test
    @DisplayName("autoCache maps to prompt_cache_options mode=implicit with optional 5m/1h ttl")
    void autoCacheAndTtlMapping() {
        OpenAIRequest reqDefault = OpenAIRequest.builder().model("qwen4-max").build();
        formatter.applyOptions(
                reqDefault,
                GenerateOptions.builder().promptCache(PromptCacheConfig.autoCache()).build(),
                null);
        assertEquals(Map.of("mode", "implicit"), toMap(reqDefault).get("prompt_cache_options"));

        OpenAIRequest req1h = OpenAIRequest.builder().model("qwen4-max").build();
        formatter.applyOptions(
                req1h,
                GenerateOptions.builder()
                        .promptCache(PromptCacheConfig.autoCache(PromptCacheTtl.ONE_HOUR))
                        .build(),
                null);
        assertEquals(
                Map.of("mode", "implicit", "ttl", "1h"), toMap(req1h).get("prompt_cache_options"));
    }

    @Test
    @DisplayName(
            "Block-level manual breakpoints emit prompt_cache_breakpoint without cache_control")
    void blockLevelBreakpointAndManualOnlyTtl() {
        Msg user =
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(
                                List.of(
                                        TextBlock.builder().text("Long document...").build(),
                                        TextBlock.builder().text("Summarize it.").build()))
                        .metadata(Map.of(MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS, List.of(0)))
                        .build();
        Msg system =
                Msg.builder()
                        .role(MsgRole.SYSTEM)
                        .content(
                                List.of(
                                        TextBlock.builder().text("Stable instructions").build(),
                                        TextBlock.builder().text("Dynamic note").build()))
                        .metadata(Map.of(MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS, List.of(0)))
                        .build();

        GenerateOptions opts =
                GenerateOptions.builder()
                        .promptCache(PromptCacheConfig.manualOnly(PromptCacheTtl.ONE_HOUR))
                        .build();
        List<OpenAIMessage> formatted = formatter.format(List.of(system, user), opts);
        OpenAIRequest req = OpenAIRequest.builder().model("qwen4-max").messages(formatted).build();
        formatter.applyOptions(req, opts, null);

        Map<String, Object> json = toMap(req);
        assertEquals(Map.of("mode", "explicit", "ttl", "1h"), json.get("prompt_cache_options"));

        List<?> wireMsgs = (List<?>) json.get("messages");
        List<?> sysParts = (List<?>) ((Map<?, ?>) wireMsgs.get(0)).get("content");
        assertEquals(2, sysParts.size());
        assertEquals(
                Map.of("mode", "explicit"),
                ((Map<?, ?>) sysParts.get(0)).get("prompt_cache_breakpoint"));
        assertFalse(((Map<?, ?>) sysParts.get(0)).containsKey("cache_control"));
        assertFalse(((Map<?, ?>) sysParts.get(1)).containsKey("prompt_cache_breakpoint"));

        List<?> userParts = (List<?>) ((Map<?, ?>) wireMsgs.get(1)).get("content");
        assertEquals(2, userParts.size());
        assertEquals(
                Map.of("mode", "explicit"),
                ((Map<?, ?>) userParts.get(0)).get("prompt_cache_breakpoint"));
        assertFalse(((Map<?, ?>) userParts.get(0)).containsKey("cache_control"));
        assertFalse(((Map<?, ?>) userParts.get(1)).containsKey("prompt_cache_breakpoint"));
    }

    @Test
    @DisplayName(
            "CACHE_BREAKPOINT_BLOCKS alone emits prompt_cache_breakpoint even with options=null")
    void basicBlockBreakpointWithoutPromptCacheOption() {
        Msg user =
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(
                                List.of(
                                        TextBlock.builder().text("Doc").build(),
                                        TextBlock.builder().text("Q").build()))
                        .metadata(Map.of(MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS, List.of(0)))
                        .build();

        List<OpenAIMessage> formatted = formatter.format(List.of(user), null);
        Map<String, Object> msgJson = toMap(formatted.get(0));
        List<?> parts = (List<?>) msgJson.get("content");
        assertEquals(
                Map.of("mode", "explicit"),
                ((Map<?, ?>) parts.get(0)).get("prompt_cache_breakpoint"));
        assertFalse(((Map<?, ?>) parts.get(0)).containsKey("cache_control"));
    }

    @Test
    @DisplayName("CACHE_CONTROL=true normalizes to prompt_cache_breakpoint when promptCache is set")
    void neverMixesPromptCacheBreakpointAndCacheControl() {
        Msg sys =
                Msg.builder()
                        .role(MsgRole.SYSTEM)
                        .textContent("Static system")
                        .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true))
                        .build();
        Msg user =
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(
                                List.of(
                                        TextBlock.builder().text("Doc").build(),
                                        TextBlock.builder().text("Q").build()))
                        .metadata(Map.of(MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS, List.of(0)))
                        .build();
        GenerateOptions opts =
                GenerateOptions.builder().promptCache(PromptCacheConfig.autoCache()).build();

        List<OpenAIMessage> formatted = formatter.format(List.of(sys, user), opts);
        for (OpenAIMessage msg : formatted) {
            List<?> parts = (List<?>) toMap(msg).get("content");
            for (Object partObj : parts) {
                assertFalse(((Map<?, ?>) partObj).containsKey("cache_control"));
            }
        }
        List<?> sysParts = (List<?>) toMap(formatted.get(0)).get("content");
        assertEquals(
                Map.of("mode", "explicit"),
                ((Map<?, ?>) sysParts.get(0)).get("prompt_cache_breakpoint"));
    }

    @Test
    @DisplayName("Combining GenerateOptions.cacheControl(true) and promptCache throws fail-fast")
    void conflictingCacheControlAndPromptCacheThrows() {
        GenerateOptions conflict =
                GenerateOptions.builder()
                        .cacheControl(true)
                        .promptCache(PromptCacheConfig.autoCache())
                        .build();
        List<Msg> msgs = List.of(Msg.builder().role(MsgRole.USER).textContent("Hi").build());

        assertThrows(IllegalArgumentException.class, () -> formatter.format(msgs, conflict));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        formatter.applyOptions(
                                OpenAIRequest.builder().model("qwen4-max").build(),
                                conflict,
                                null));
    }

    @Test
    @DisplayName("additionalBodyParams prompt_cache_options overrides without duplicate JSON keys")
    void additionalBodyParamsOverrideProducesSingleKey() {
        GenerateOptions opts =
                GenerateOptions.builder()
                        .promptCache(PromptCacheConfig.autoCache(PromptCacheTtl.FIVE_MINUTES))
                        .additionalBodyParam(
                                "prompt_cache_options", Map.of("mode", "explicit", "ttl", "1h"))
                        .build();
        OpenAIRequest req = OpenAIRequest.builder().model("qwen4-max").build();
        formatter.applyOptions(req, opts, null);

        String rawJson = JsonUtils.getJsonCodec().toJson(req);
        assertEquals(1, rawJson.split("\"prompt_cache_options\"", -1).length - 1);
        assertEquals(
                Map.of("mode", "explicit", "ttl", "1h"), toMap(req).get("prompt_cache_options"));
    }

    @Test
    @DisplayName("MultiAgent formatter preserves block breakpoints, mid-group breakpoints, and TTL")
    void multiAgentManualAndAutoCache() {
        Msg sys =
                Msg.builder()
                        .role(MsgRole.SYSTEM)
                        .textContent("System")
                        .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true))
                        .build();
        Msg alice =
                Msg.builder()
                        .name("Alice")
                        .role(MsgRole.USER)
                        .content(
                                List.of(
                                        TextBlock.builder().text("Shared reference").build(),
                                        TextBlock.builder().text("Note").build()))
                        .metadata(Map.of(MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS, List.of(0)))
                        .build();
        Msg bob =
                Msg.builder()
                        .name("Bob")
                        .role(MsgRole.ASSISTANT)
                        .textContent("Analysis complete")
                        .build();

        GenerateOptions opts =
                GenerateOptions.builder()
                        .promptCache(PromptCacheConfig.autoCache(PromptCacheTtl.ONE_HOUR))
                        .build();
        List<OpenAIMessage> formatted = multiFormatter.format(List.of(sys, alice, bob), opts);
        assertEquals(2, formatted.size());

        List<?> sysParts = (List<?>) toMap(formatted.get(0)).get("content");
        assertEquals(
                Map.of("mode", "explicit"),
                ((Map<?, ?>) sysParts.get(0)).get("prompt_cache_breakpoint"));

        List<?> mergedParts = (List<?>) toMap(formatted.get(1)).get("content");
        assertEquals(2, mergedParts.size());
        Map<?, ?> part0 = (Map<?, ?>) mergedParts.get(0);
        Map<?, ?> part1 = (Map<?, ?>) mergedParts.get(1);
        assertTrue(String.valueOf(part0.get("text")).contains("Shared reference"));
        assertEquals(Map.of("mode", "explicit"), part0.get("prompt_cache_breakpoint"));
        assertFalse(part0.containsKey("cache_control"));
        assertTrue(String.valueOf(part1.get("text")).contains("Bob: Analysis complete"));
        assertFalse(part1.containsKey("prompt_cache_breakpoint"));
    }

    @Test
    @DisplayName("Non-streaming response parsing extracts 5m/1h creation without double-counting")
    void parsesCreateAndHitUsageWithoutDoubleCounting() {
        String createJson =
                """
                {
                  "id": "chatcmpl-1",
                  "object": "chat.completion",
                  "choices": [{"index": 0, "message": {"role": "assistant", "content": "OK"}, "finish_reason": "stop"}],
                  "usage": {
                    "prompt_tokens": 2304,
                    "completion_tokens": 128,
                    "total_tokens": 2432,
                    "prompt_tokens_details": {
                      "text_tokens": 2304,
                      "cached_tokens": 0,
                      "cache_write_tokens": 2048,
                      "cache_creation_input_tokens": 2048,
                      "cache_type": "ephemeral",
                      "cache_creation": {
                        "ephemeral_5m_input_tokens": 2048,
                        "ephemeral_1h_input_tokens": 0
                      }
                    }
                  }
                }
                """;
        OpenAIResponse createResp =
                JsonUtils.getJsonCodec().fromJson(createJson, OpenAIResponse.class);
        ChatUsage createUsage = parser.parseResponse(createResp, Instant.now()).getUsage();
        assertNotNull(createUsage);
        assertEquals(2304, createUsage.getInputTokens());
        assertEquals(0, createUsage.getCachedTokens());
        assertEquals(2048, createUsage.getCacheCreationTokens());
        assertEquals(2048, createUsage.getCacheCreation5mTokens());
        assertEquals(0, createUsage.getCacheCreation1hTokens());

        String hitJson =
                """
                {
                  "id": "chatcmpl-2",
                  "object": "chat.completion",
                  "choices": [{"index": 0, "message": {"role": "assistant", "content": "OK"}, "finish_reason": "stop"}],
                  "usage": {
                    "prompt_tokens": 2304,
                    "completion_tokens": 64,
                    "prompt_tokens_details": {
                      "cached_tokens": 2048,
                      "cache_write_tokens": 0,
                      "cache_creation_input_tokens": 0,
                      "cache_creation": {
                        "ephemeral_5m_input_tokens": 0,
                        "ephemeral_1h_input_tokens": 0
                      }
                    }
                  }
                }
                """;
        OpenAIResponse hitResp = JsonUtils.getJsonCodec().fromJson(hitJson, OpenAIResponse.class);
        ChatUsage hitUsage = parser.parseResponse(hitResp, Instant.now()).getUsage();
        assertNotNull(hitUsage);
        assertEquals(2048, hitUsage.getCachedTokens());
        assertEquals(0, hitUsage.getCacheCreationTokens());
        assertEquals(0, hitUsage.getCacheCreation5mTokens());
        assertEquals(0, hitUsage.getCacheCreation1hTokens());

        String fallbackCreateJson =
                """
                {
                  "id": "chatcmpl-3",
                  "object": "chat.completion",
                  "choices": [{"index": 0, "message": {"role": "assistant", "content": "OK"}, "finish_reason": "stop"}],
                  "usage": {
                    "prompt_tokens": 2100,
                    "completion_tokens": 10,
                    "prompt_tokens_details": {
                      "cached_tokens": 0,
                      "cache_creation_input_tokens": 2048,
                      "cache_creation": {
                        "ephemeral_5m_input_tokens": 0,
                        "ephemeral_1h_input_tokens": 2048
                      }
                    }
                  }
                }
                """;
        OpenAIResponse fallbackResp =
                JsonUtils.getJsonCodec().fromJson(fallbackCreateJson, OpenAIResponse.class);
        ChatUsage fallbackUsage = parser.parseResponse(fallbackResp, Instant.now()).getUsage();
        assertEquals(2048, fallbackUsage.getCacheCreationTokens());
        assertEquals(0, fallbackUsage.getCacheCreation5mTokens());
        assertEquals(2048, fallbackUsage.getCacheCreation1hTokens());
    }

    @Test
    @DisplayName(
            "Streaming Qwen4 call sends stream_options.include_usage and parses final cache"
                    + " breakdown")
    void streamingCreateAndUsageEndToEnd() {
        String chunk1 =
                "{\"id\":\"chatcmpl-s1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"Hi\"}}]}";
        String chunkUsage =
                """
                {
                  "id": "chatcmpl-s1",
                  "object": "chat.completion.chunk",
                  "choices": [],
                  "usage": {
                    "prompt_tokens": 2056,
                    "completion_tokens": 12,
                    "prompt_tokens_details": {
                      "cached_tokens": 0,
                      "cache_write_tokens": 2048,
                      "cache_creation_input_tokens": 2048,
                      "cache_creation": {
                        "ephemeral_5m_input_tokens": 0,
                        "ephemeral_1h_input_tokens": 2048
                      }
                    }
                  }
                }
                """;
        CapturingStreamingTransport transport =
                new CapturingStreamingTransport(Flux.just(chunk1, chunkUsage, "[DONE]"));

        OpenAIChatModel model =
                OpenAIChatModel.builder()
                        .apiKey("test-key")
                        .baseUrl("https://ws.cn-beijing.maas.aliyuncs.com/compatible-mode/v1")
                        .modelName("qwen4-max")
                        .stream(true)
                        .httpTransport(transport)
                        .generateOptions(
                                GenerateOptions.builder()
                                        .promptCache(
                                                PromptCacheConfig.autoCache(
                                                        PromptCacheTtl.ONE_HOUR))
                                        .build())
                        .build();

        List<ChatResponse> responses =
                model.stream(
                                List.of(
                                        Msg.builder()
                                                .role(MsgRole.USER)
                                                .textContent("Long text")
                                                .build()),
                                null,
                                null)
                        .collectList()
                        .block();

        assertNotNull(transport.lastRequest);
        Map<String, Object> reqJson =
                JsonUtils.getJsonCodec()
                        .fromJson(
                                transport.lastRequest.getBody(),
                                new TypeReference<Map<String, Object>>() {});
        assertEquals(Map.of("include_usage", true), reqJson.get("stream_options"));
        assertEquals(Map.of("mode", "implicit", "ttl", "1h"), reqJson.get("prompt_cache_options"));

        assertNotNull(responses);
        ChatUsage finalUsage =
                responses.stream()
                        .map(ChatResponse::getUsage)
                        .filter(u -> u != null)
                        .reduce((a, b) -> b)
                        .orElse(null);
        assertNotNull(finalUsage);
        assertEquals(2056, finalUsage.getInputTokens());
        assertEquals(2048, finalUsage.getCacheCreationTokens());
        assertEquals(0, finalUsage.getCacheCreation5mTokens());
        assertEquals(2048, finalUsage.getCacheCreation1hTokens());
    }

    @Test
    void multiAgentKeepsMarkedPrefixWhenHistoryGrows() {
        GenerateOptions options =
                GenerateOptions.builder().promptCache(PromptCacheConfig.manualOnly()).build();
        Msg tail = Msg.builder().role(MsgRole.USER).name("Bob").textContent("Next turn").build();
        for (Map<String, Object> marker :
                List.<Map<String, Object>>of(
                        Map.of(MessageMetadataKeys.CACHE_CONTROL, true),
                        Map.of(MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS, List.of(0)))) {
            Msg prefix =
                    Msg.builder()
                            .role(MsgRole.USER)
                            .name("Alice")
                            .textContent("Stable context")
                            .metadata(marker)
                            .build();
            List<?> first =
                    (List<?>)
                            toMap(multiFormatter.format(List.of(prefix), options).get(0))
                                    .get("content");
            List<?> next =
                    (List<?>)
                            toMap(multiFormatter.format(List.of(prefix, tail), options).get(0))
                                    .get("content");
            assertEquals(first.get(0), next.get(0));
            Map<?, ?> marked = (Map<?, ?>) first.get(0);
            assertEquals(Map.of("mode", "explicit"), marked.get("prompt_cache_breakpoint"));
            assertTrue(marked.get("text").toString().endsWith("Alice: Stable context\n"));
            assertEquals("</history>\n", ((Map<?, ?>) first.get(1)).get("text"));
            assertFalse(((Map<?, ?>) next.get(1)).containsKey("prompt_cache_breakpoint"));
        }
    }

    @Test
    void legacyMultiAgentMarkerRemainsAtMergedMessageEnd() {
        Msg prefix =
                Msg.builder()
                        .role(MsgRole.USER)
                        .name("Alice")
                        .textContent("Reference")
                        .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true))
                        .build();
        Msg tail = Msg.builder().role(MsgRole.USER).name("Bob").textContent("Next turn").build();
        List<?> content =
                (List<?>) toMap(multiFormatter.format(List.of(prefix, tail)).get(0)).get("content");

        assertEquals(1, content.size());
        Map<?, ?> part = (Map<?, ?>) content.get(0);
        assertTrue(
                part.get("text")
                        .toString()
                        .endsWith("Alice: Reference\nBob: Next turn\n</history>\n"));
        assertEquals(Map.of("type", "ephemeral"), part.get("cache_control"));
        assertFalse(part.containsKey("prompt_cache_breakpoint"));
    }

    @Test
    void invalidBlockIndicesDoNotChangeTheContentShape() {
        Msg user =
                Msg.builder()
                        .role(MsgRole.USER)
                        .textContent("Question")
                        .metadata(
                                Map.of(
                                        MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS,
                                        List.of(-1, 8, 0.25, 4294967296L)))
                        .build();
        assertEquals("Question", toMap(formatter.format(List.of(user)).get(0)).get("content"));
    }

    @Test
    void toolResultBreakpointCoversTheWholeResultBlock() {
        Msg tool =
                Msg.builder()
                        .role(MsgRole.TOOL)
                        .content(
                                ToolResultBlock.builder()
                                        .id("tool-1")
                                        .name("lookup")
                                        .output(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("First segment")
                                                                .build(),
                                                        TextBlock.builder()
                                                                .text("Second segment")
                                                                .build()))
                                        .build())
                        .metadata(Map.of(MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS, List.of(0)))
                        .build();
        Map<String, Object> wire = toMap(formatter.format(List.of(tool)).get(0));
        List<?> parts = (List<?>) wire.get("content");

        assertEquals("tool-1", wire.get("tool_call_id"));
        assertEquals(1, parts.size());
        Map<?, ?> part = (Map<?, ?>) parts.get(0);
        assertTrue(part.get("text").toString().contains("First segment"));
        assertTrue(part.get("text").toString().contains("Second segment"));
        assertEquals(Map.of("mode", "explicit"), part.get("prompt_cache_breakpoint"));
    }

    @Test
    void parallelToolResultBreakpointsStayOnTheirOriginalBlocks() {
        for (int markedIndex = 0; markedIndex < 2; markedIndex++) {
            Msg batch =
                    Msg.builder()
                            .role(MsgRole.TOOL)
                            .content(
                                    List.of(
                                            ToolResultBlock.builder()
                                                    .id("tool-1")
                                                    .name("lookup")
                                                    .output(
                                                            List.of(
                                                                    TextBlock.builder()
                                                                            .text("A")
                                                                            .build()))
                                                    .build(),
                                            ToolResultBlock.builder()
                                                    .id("tool-2")
                                                    .name("lookup")
                                                    .output(
                                                            List.of(
                                                                    TextBlock.builder()
                                                                            .text("B")
                                                                            .build()))
                                                    .build()))
                            .metadata(
                                    Map.of(
                                            MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS,
                                            List.of(markedIndex)))
                            .build();

            List<OpenAIMessage> formatted = formatter.format(List.of(batch));
            assertEquals(2, formatted.size());
            for (int i = 0; i < 2; i++) {
                Map<String, Object> wire = toMap(formatted.get(i));
                assertEquals("tool-" + (i + 1), wire.get("tool_call_id"));
                if (i == markedIndex) {
                    List<?> parts = (List<?>) wire.get("content");
                    assertEquals(1, parts.size());
                    Map<?, ?> part = (Map<?, ?>) parts.get(0);
                    assertEquals(Map.of("mode", "explicit"), part.get("prompt_cache_breakpoint"));
                } else {
                    assertEquals(i == 0 ? "A" : "B", wire.get("content"));
                }
            }
        }
    }

    @Test
    void streamOptionsOverrideSerializesOneFieldAndKeepsCustomKeys() {
        OpenAIRequest request =
                OpenAIRequest.builder().model("qwen4-max").stream(true)
                        .streamOptions(new OpenAIStreamOptions(true))
                        .build();
        Map<String, Boolean> override =
                Map.of("include_usage", false, "include_obfuscation", false);
        formatter.applyOptions(
                request,
                GenerateOptions.builder()
                        .promptCache(PromptCacheConfig.autoCache())
                        .additionalBodyParam("stream_options", override)
                        .build(),
                null);

        String wire = JsonUtils.getJsonCodec().toJson(request);
        assertEquals(1, wire.split("\"stream_options\"", -1).length - 1);
        assertEquals(override, toMap(request).get("stream_options"));
    }

    @Test
    void multiAgentIsolatesHarnessTailProjectionFromManualPromptCacheBreakpoints() {
        var multi = new OpenAIMultiAgentFormatter();
        Msg alice =
                Msg.builder()
                        .role(MsgRole.USER)
                        .name("Alice")
                        .textContent("Shared reference")
                        .metadata(Map.of(MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS, List.of(0)))
                        .build();
        Msg bob = Msg.builder().role(MsgRole.USER).name("Bob").textContent("Working notes").build();
        Msg tail =
                Msg.builder()
                        .role(MsgRole.USER)
                        .textContent("<RUNTIME_STATE>volatile</RUNTIME_STATE>")
                        .metadata(
                                Map.of(
                                        MessageMetadataKeys.CACHE_CONTROL, false,
                                        PromptCacheMetadata.CACHE_CONTROL_PROJECTION, true))
                        .build();
        GenerateOptions options =
                GenerateOptions.builder()
                        .promptCache(PromptCacheConfig.manualOnly(PromptCacheTtl.ONE_HOUR))
                        .build();

        List<OpenAIMessage> formatted = multi.format(List.of(alice, bob, tail), options);
        assertEquals(2, formatted.size());
        List<?> mergedParts = (List<?>) toMap(formatted.get(0)).get("content");
        assertEquals(2, mergedParts.size());
        Map<?, ?> part0 = (Map<?, ?>) mergedParts.get(0);
        Map<?, ?> part1 = (Map<?, ?>) mergedParts.get(1);
        assertEquals(Map.of("mode", "explicit"), part0.get("prompt_cache_breakpoint"));
        assertFalse(part0.containsKey("cache_control"));
        assertFalse(part1.containsKey("prompt_cache_breakpoint"));
        assertFalse(part1.containsKey("cache_control"));

        Map<String, Object> tailWire = toMap(formatted.get(1));
        assertFalse(tailWire.containsKey("prompt_cache_breakpoint"));
        assertFalse(tailWire.containsKey("cache_control"));
        List<?> tailParts = (List<?>) tailWire.get("content");
        for (Object part : tailParts) {
            Map<?, ?> tailPart = (Map<?, ?>) part;
            assertFalse(tailPart.containsKey("prompt_cache_breakpoint"));
            assertFalse(tailPart.containsKey("cache_control"));
        }

        List<OpenAIMessage> updated =
                multi.format(
                        List.of(
                                alice,
                                bob,
                                tail.withContent(
                                        List.of(
                                                TextBlock.builder()
                                                        .text(
                                                                "<RUNTIME_STATE>changed</RUNTIME_STATE>")
                                                        .build()))),
                        options);
        assertEquals(toMap(formatted.get(0)), toMap(updated.get(0)));
    }

    private static Map<String, Object> toMap(Object value) {
        return JsonUtils.getJsonCodec()
                .fromJson(
                        JsonUtils.getJsonCodec().toJson(value),
                        new TypeReference<Map<String, Object>>() {});
    }

    private static final class CapturingStreamingTransport implements HttpTransport {
        private final Flux<String> streamFlux;
        private HttpRequest lastRequest;

        private CapturingStreamingTransport(Flux<String> streamFlux) {
            this.streamFlux = streamFlux;
        }

        @Override
        public HttpResponse execute(HttpRequest request) {
            this.lastRequest = request;
            return HttpResponse.builder().statusCode(200).body("{}").build();
        }

        @Override
        public Flux<String> stream(HttpRequest request) {
            this.lastRequest = request;
            return streamFlux;
        }

        @Override
        public void close() {}
    }
}
