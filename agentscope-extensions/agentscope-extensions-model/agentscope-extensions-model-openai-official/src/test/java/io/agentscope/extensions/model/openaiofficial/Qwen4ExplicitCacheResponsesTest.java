/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.core.type.TypeReference;
import com.openai.core.ObjectMappers;
import com.openai.models.responses.Response;
import com.openai.models.responses.ResponseCompletedEvent;
import com.openai.models.responses.ResponseCreateParams;
import com.openai.models.responses.ResponseInputItem;
import com.openai.models.responses.ResponseStreamEvent;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.FileIdSource;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.PromptCacheConfig;
import io.agentscope.core.model.PromptCacheTtl;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Tests for Qwen4 explicit input prefix caching on OpenAI-compatible Responses API. */
class Qwen4ExplicitCacheResponsesTest {

    private static final String MODEL = "qwen4-max";

    @Test
    @DisplayName("Default request omits prompt_cache_options and keeps string input content")
    void defaultRequestUnchanged() throws Exception {
        Msg user = Msg.builder().role(MsgRole.USER).textContent("Hello").build();
        ResponseCreateParams params =
                ResponsesRequestMapper.map(
                        List.of(user),
                        null,
                        null,
                        GenerateOptions.builder().modelName(MODEL).stream(false).build(),
                        null,
                        null,
                        ResponsesRequestMapper::mapHistory);

        Map<String, Object> body = serializeBody(params);
        assertFalse(body.containsKey("prompt_cache_options"));
        List<?> input = (List<?>) body.get("input");
        assertTrue(((Map<?, ?>) input.get(0)).get("content") instanceof String);
    }

    @Test
    @DisplayName("PromptCacheConfig maps autoCache and manualOnly with 5m/1h TTLs without failure")
    void promptCacheConfigSerializationAndTtls() throws Exception {
        Msg user = Msg.builder().role(MsgRole.USER).textContent("Hello").build();

        ResponseCreateParams auto1h =
                ResponsesRequestMapper.map(
                        List.of(user),
                        null,
                        null,
                        GenerateOptions.builder()
                                .modelName(MODEL)
                                .promptCache(PromptCacheConfig.autoCache(PromptCacheTtl.ONE_HOUR))
                                .build(),
                        null,
                        null,
                        ResponsesRequestMapper::mapHistory);
        assertEquals(
                Map.of("mode", "implicit", "ttl", "1h"),
                serializeBody(auto1h).get("prompt_cache_options"));

        ResponseCreateParams manual5m =
                ResponsesRequestMapper.map(
                        List.of(user),
                        null,
                        null,
                        GenerateOptions.builder()
                                .modelName(MODEL)
                                .promptCache(
                                        PromptCacheConfig.manualOnly(PromptCacheTtl.FIVE_MINUTES))
                                .build(),
                        null,
                        null,
                        ResponsesRequestMapper::mapHistory);
        assertEquals(
                Map.of("mode", "explicit", "ttl", "5m"),
                serializeBody(manual5m).get("prompt_cache_options"));

        // Responses defaults omitted mode to "implicit"; TTL-only must explicitly select
        // "explicit".
        ResponseCreateParams ttlOnly =
                ResponsesRequestMapper.map(
                        List.of(user),
                        null,
                        null,
                        GenerateOptions.builder()
                                .modelName(MODEL)
                                .promptCache(
                                        PromptCacheConfig.builder()
                                                .ttl(PromptCacheTtl.ONE_HOUR)
                                                .build())
                                .build(),
                        null,
                        null,
                        ResponsesRequestMapper::mapHistory);
        assertEquals(
                Map.of("mode", "explicit", "ttl", "1h"),
                serializeBody(ttlOnly).get("prompt_cache_options"));
    }

    @Test
    @DisplayName("additionalBodyParams prompt_cache_options accepts 5m, 1h, 30m, 12h")
    void additionalBodyParamsSupportsQwen4TtlsAndOpenAiTtls() throws Exception {
        Msg user = Msg.builder().role(MsgRole.USER).textContent("Hello").build();
        for (String ttl : List.of("5m", "1h", "30m", "12h")) {
            ResponseCreateParams params =
                    ResponsesRequestMapper.map(
                            List.of(user),
                            null,
                            null,
                            GenerateOptions.builder()
                                    .modelName(MODEL)
                                    .additionalBodyParam(
                                            "prompt_cache_options",
                                            Map.of("mode", "explicit", "ttl", ttl))
                                    .build(),
                            null,
                            null,
                            ResponsesRequestMapper::mapHistory);
            assertEquals(
                    Map.of("mode", "explicit", "ttl", ttl),
                    serializeBody(params).get("prompt_cache_options"));
        }
    }

    @Test
    @DisplayName(
            "Manual breakpoints serialize prompt_cache_breakpoint on text, image, file, system")
    void manualBreakpointsOnSystemUserAssistant() throws Exception {
        Msg system =
                Msg.builder()
                        .role(MsgRole.SYSTEM)
                        .textContent("Static instructions")
                        .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true))
                        .build();
        Msg user =
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(
                                List.of(
                                        TextBlock.builder().text("Long doc prefix").build(),
                                        ImageBlock.builder()
                                                .source(
                                                        URLSource.builder()
                                                                .url("https://example.com/a.png")
                                                                .build())
                                                .build(),
                                        DocumentBlock.builder()
                                                .source(
                                                        FileIdSource.builder()
                                                                .fileId("file-123")
                                                                .provider("openai")
                                                                .build())
                                                .build(),
                                        TextBlock.builder().text("Variable question").build()))
                        .metadata(
                                Map.of(
                                        MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS,
                                        List.of(0, 1, 2)))
                        .build();
        Msg assistant =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(
                                List.of(
                                        TextBlock.builder().text("Reusable answer").build(),
                                        TextBlock.builder().text("Tail").build()))
                        .metadata(Map.of(MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS, List.of(0)))
                        .build();

        ResponseCreateParams params =
                ResponsesRequestMapper.map(
                        List.of(system, user, assistant),
                        null,
                        null,
                        GenerateOptions.builder()
                                .modelName(MODEL)
                                .promptCache(PromptCacheConfig.manualOnly(PromptCacheTtl.ONE_HOUR))
                                .build(),
                        null,
                        null,
                        ResponsesRequestMapper::mapHistory);

        Map<String, Object> body = serializeBody(params);
        List<?> input = (List<?>) body.get("input");
        assertEquals(3, input.size());

        List<?> sysContent = (List<?>) ((Map<?, ?>) input.get(0)).get("content");
        assertEquals(
                Map.of("mode", "explicit"),
                ((Map<?, ?>) sysContent.get(0)).get("prompt_cache_breakpoint"));

        List<?> userContent = (List<?>) ((Map<?, ?>) input.get(1)).get("content");
        assertEquals(4, userContent.size());
        assertEquals(
                Map.of("mode", "explicit"),
                ((Map<?, ?>) userContent.get(0)).get("prompt_cache_breakpoint"));
        assertEquals(
                Map.of("mode", "explicit"),
                ((Map<?, ?>) userContent.get(1)).get("prompt_cache_breakpoint"));
        assertEquals(
                Map.of("mode", "explicit"),
                ((Map<?, ?>) userContent.get(2)).get("prompt_cache_breakpoint"));
        assertFalse(((Map<?, ?>) userContent.get(3)).containsKey("prompt_cache_breakpoint"));

        List<?> assistantContent = (List<?>) ((Map<?, ?>) input.get(2)).get("content");
        assertEquals(2, assistantContent.size());
        assertEquals("input_text", ((Map<?, ?>) assistantContent.get(0)).get("type"));
        assertEquals(
                Map.of("mode", "explicit"),
                ((Map<?, ?>) assistantContent.get(0)).get("prompt_cache_breakpoint"));
        assertFalse(((Map<?, ?>) assistantContent.get(1)).containsKey("prompt_cache_breakpoint"));
    }

    @Test
    @DisplayName("Multi-agent formatter preserves block and message breakpoints in merged history")
    void multiAgentManualBreakpoints() throws Exception {
        ResponsesMultiAgentFormatter multiFormatter = new ResponsesMultiAgentFormatter();
        Msg alice =
                Msg.builder()
                        .name("Alice")
                        .role(MsgRole.USER)
                        .content(
                                List.of(
                                        TextBlock.builder().text("Stable context").build(),
                                        TextBlock.builder().text("Next point").build()))
                        .metadata(Map.of(MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS, List.of(0)))
                        .build();
        Msg bob =
                Msg.builder()
                        .name("Bob")
                        .role(MsgRole.ASSISTANT)
                        .textContent("Reply")
                        .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true))
                        .build();

        List<ResponseInputItem> items = multiFormatter.formatHistory(List.of(alice, bob));
        ResponseCreateParams params =
                ResponseCreateParams.builder().model(MODEL).inputOfResponse(items).build();
        List<?> input = (List<?>) serializeBody(params).get("input");
        List<?> parts = (List<?>) ((Map<?, ?>) input.get(0)).get("content");
        assertEquals(3, parts.size());
        assertEquals(
                Map.of("mode", "explicit"),
                ((Map<?, ?>) parts.get(0)).get("prompt_cache_breakpoint"));
        assertEquals(
                Map.of("mode", "explicit"),
                ((Map<?, ?>) parts.get(1)).get("prompt_cache_breakpoint"));
        assertEquals(Map.of("type", "input_text", "text", "</history>\n"), parts.get(2));
    }

    @Test
    @DisplayName(
            "Parses Qwen4 Responses JSON usage (5m/1h creation details) and prompt_cache_options")
    void parsesQwen4NonStreamingAndStreamingUsageAndMetadata() throws Exception {
        String createResponseJson =
                """
                {
                  "id": "resp_qwen4_1",
                  "object": "response",
                  "created_at": 1700000000.0,
                  "status": "completed",
                  "model": "qwen4-max",
                  "output": [
                    {
                      "id": "msg_1",
                      "type": "message",
                      "status": "completed",
                      "role": "assistant",
                      "content": [{"type": "output_text", "text": "Summary.", "annotations": []}]
                    }
                  ],
                  "parallel_tool_calls": true,
                  "tool_choice": "auto",
                  "tools": [],
                  "prompt_cache_options": {
                    "mode": "explicit",
                    "ttl": "5m"
                  },
                  "usage": {
                    "input_tokens": 4498,
                    "input_tokens_details": {
                      "cached_tokens": 0,
                      "cache_write_tokens": 4488,
                      "cache_write_tokens_details": {
                        "ttl_5m_tokens": 4488,
                        "ttl_1h_tokens": 0
                      }
                    },
                    "output_tokens": 32,
                    "output_tokens_details": {
                      "reasoning_tokens": 12
                    },
                    "total_tokens": 4530
                  }
                }
                """;
        Response sdkCreateResp =
                ObjectMappers.jsonMapper().readValue(createResponseJson, Response.class);
        ChatResponse parsedCreate =
                ResponsesResponseParser.parse(sdkCreateResp, MODEL, Instant.now());

        ChatUsage createUsage = parsedCreate.getUsage();
        assertNotNull(createUsage);
        assertEquals(4498, createUsage.getInputTokens());
        assertEquals(32, createUsage.getOutputTokens());
        assertEquals(0, createUsage.getCachedTokens());
        assertEquals(4488, createUsage.getCacheCreationTokens());
        assertEquals(4488, createUsage.getCacheCreation5mTokens());
        assertEquals(0, createUsage.getCacheCreation1hTokens());
        assertEquals(12, createUsage.getReasoningTokens());
        assertEquals(
                Map.of("mode", "explicit", "ttl", "5m"),
                parsedCreate
                        .getMetadata()
                        .get(OpenAIOfficialConstants.MD_RESPONSE_PROMPT_CACHE_OPTIONS));

        String hitResponseJson =
                """
                {
                  "id": "resp_qwen4_2",
                  "object": "response",
                  "created_at": 1700000010.0,
                  "status": "completed",
                  "model": "qwen4-max",
                  "output": [],
                  "parallel_tool_calls": true,
                  "tool_choice": "auto",
                  "tools": [],
                  "prompt_cache_options": {
                    "mode": "implicit",
                    "ttl": "1h"
                  },
                  "usage": {
                    "input_tokens": 4498,
                    "input_tokens_details": {
                      "cached_tokens": 4488,
                      "cache_write_tokens": 0,
                      "cache_write_tokens_details": {
                        "ttl_5m_tokens": 0,
                        "ttl_1h_tokens": 0
                      }
                    },
                    "output_tokens": 16,
                    "output_tokens_details": {
                      "reasoning_tokens": 0
                    },
                    "total_tokens": 4514
                  }
                }
                """;
        Response sdkHitResp = ObjectMappers.jsonMapper().readValue(hitResponseJson, Response.class);
        ResponseStreamEvent completedEvent =
                ResponseStreamEvent.ofCompleted(
                        ResponseCompletedEvent.builder()
                                .response(sdkHitResp)
                                .sequenceNumber(1L)
                                .build());

        List<ChatResponse> streamResponses =
                ResponsesStreamingAssembler.assemble(
                                TestSdkFixtures.streamOf(List.of(completedEvent)),
                                MODEL,
                                Instant.now())
                        .collectList()
                        .block();
        assertNotNull(streamResponses);
        assertEquals(1, streamResponses.size());
        ChatResponse terminal = streamResponses.get(0);
        assertNotNull(terminal.getUsage());
        assertEquals(4488, terminal.getUsage().getCachedTokens());
        assertEquals(0, terminal.getUsage().getCacheCreationTokens());
        assertEquals(0, terminal.getUsage().getCacheCreation5mTokens());
        assertEquals(0, terminal.getUsage().getCacheCreation1hTokens());
        assertEquals(
                Map.of("mode", "implicit", "ttl", "1h"),
                terminal.getMetadata()
                        .get(OpenAIOfficialConstants.MD_RESPONSE_PROMPT_CACHE_OPTIONS));
    }

    @Test
    void multiAgentKeepsMarkedPrefixWhenHistoryGrows() throws Exception {
        ResponsesMultiAgentFormatter formatter = new ResponsesMultiAgentFormatter();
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
            var first =
                    formatter
                            .formatHistory(List.of(prefix))
                            .get(0)
                            .asEasyInputMessage()
                            .contentOrThrow()
                            .asResponseInputMessageContentList();
            var next =
                    formatter
                            .formatHistory(List.of(prefix, tail))
                            .get(0)
                            .asEasyInputMessage()
                            .contentOrThrow()
                            .asResponseInputMessageContentList();
            assertEquals(first.get(0), next.get(0));
            var marked = first.get(0).asInputText();
            assertTrue(marked.promptCacheBreakpoint().isPresent());
            assertTrue(marked.textOrThrow().endsWith("Alice: Stable context\n"));
            assertEquals("</history>\n", first.get(1).asInputText().textOrThrow());
        }
    }

    @Test
    void reportsBreakpointsOnUnmarkableToolItems() {
        Msg call =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(
                                List.of(
                                        TextBlock.builder().text("Call tool").build(),
                                        ToolUseBlock.builder()
                                                .id("call-1")
                                                .name("lookup")
                                                .input(Map.of())
                                                .build()))
                        .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true))
                        .build();
        Msg result =
                Msg.builder()
                        .role(MsgRole.TOOL)
                        .content(
                                ToolResultBlock.builder()
                                        .id("call-1")
                                        .name("lookup")
                                        .output(TextBlock.builder().text("Value").build())
                                        .build())
                        .metadata(Map.of(MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS, List.of(0)))
                        .build();
        for (Msg unsupported : List.of(call, result)) {
            var failure =
                    assertThrows(
                            OpenAIOfficialModelException.class,
                            () -> ResponsesRequestMapper.mapHistory(List.of(unsupported)));
            assertTrue(failure.getMessage().contains("Responses prompt cache breakpoints"));
        }
    }

    private static Map<String, Object> serializeBody(ResponseCreateParams params) throws Exception {
        String json = ObjectMappers.jsonMapper().writeValueAsString(params._body());
        return ObjectMappers.jsonMapper()
                .readValue(json, new TypeReference<Map<String, Object>>() {});
    }
}
