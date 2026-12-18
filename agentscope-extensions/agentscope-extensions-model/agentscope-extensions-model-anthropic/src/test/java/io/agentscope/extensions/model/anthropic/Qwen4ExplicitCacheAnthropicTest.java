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
package io.agentscope.extensions.model.anthropic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import com.anthropic.core.ObjectMappers;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.RawMessageStreamEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.internal.PromptCacheMetadata;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ModelException;
import io.agentscope.core.model.PromptCacheConfig;
import io.agentscope.core.model.PromptCacheTtl;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.extensions.model.anthropic.formatter.AnthropicBaseFormatter;
import io.agentscope.extensions.model.anthropic.formatter.AnthropicChatFormatter;
import io.agentscope.extensions.model.anthropic.formatter.AnthropicMultiAgentFormatter;
import io.agentscope.extensions.model.anthropic.formatter.AnthropicResponseParser;
import io.agentscope.extensions.model.anthropic.formatter.AnthropicToolsHelper;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.AbstractList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

/**
 * Tests Qwen4 explicit prompt caching support across Anthropic Messages request formatting,
 * multi-agent formatting, HTTP wire serialization, and response usage parsing.
 */
class Qwen4ExplicitCacheAnthropicTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String MODEL_NAME = "qwen3.5-plus";

    private static JsonNode serializeRequest(
            AnthropicBaseFormatter formatter,
            List<Msg> msgs,
            List<ToolSchema> tools,
            GenerateOptions options,
            GenerateOptions defaultOptions)
            throws Exception {
        GenerateOptions effective = GenerateOptions.mergeOptions(options, defaultOptions);
        MessageCreateParams.Builder builder =
                MessageCreateParams.builder().model(MODEL_NAME).maxTokens(1024);

        formatter.applySystemMessage(builder, msgs, effective);
        List<Msg> conversation =
                !msgs.isEmpty() && msgs.get(0).getRole() == MsgRole.SYSTEM
                        ? msgs.subList(1, msgs.size())
                        : msgs;
        List<MessageParam> formatted = formatter.format(conversation, effective);
        if (effective != null && Boolean.TRUE.equals(effective.getCacheControl())) {
            formatted = formatter.applyCacheControl(formatted, effective);
        }
        for (MessageParam param : formatted) {
            builder.addMessage(param);
        }
        formatter.applyOptions(builder, options, defaultOptions);
        formatter.applyTools(builder, tools);
        String raw = ObjectMappers.jsonMapper().writeValueAsString(builder.build()._body());
        return JSON.readTree(raw);
    }

    @Test
    void testDefaultBehaviorUnchanged() throws Exception {
        AnthropicChatFormatter formatter = new AnthropicChatFormatter();
        List<Msg> msgs =
                List.of(
                        Msg.builder().role(MsgRole.SYSTEM).textContent("System prompt").build(),
                        Msg.builder().role(MsgRole.USER).textContent("Hello").build());

        JsonNode body = serializeRequest(formatter, msgs, List.of(), null, null);

        assertFalse(body.has("cache_control"));
        assertTrue(body.get("system").isTextual());
        assertEquals("System prompt", body.get("system").asText());
        assertFalse(body.get("messages").get(0).get("content").get(0).has("cache_control"));
    }

    @Test
    void testAutoCacheDefault5mAnd1hTopLevelControl() throws Exception {
        AnthropicChatFormatter formatter = new AnthropicChatFormatter();
        List<Msg> msgs =
                List.of(
                        Msg.builder()
                                .role(MsgRole.SYSTEM)
                                .textContent("Long system context")
                                .build(),
                        Msg.builder().role(MsgRole.USER).textContent("Turn 1").build());

        JsonNode defaultAuto =
                serializeRequest(
                        formatter,
                        msgs,
                        List.of(),
                        GenerateOptions.builder()
                                .promptCache(PromptCacheConfig.autoCache())
                                .build(),
                        null);
        assertEquals("ephemeral", defaultAuto.get("cache_control").get("type").asText());
        assertFalse(defaultAuto.get("cache_control").has("ttl"));
        assertTrue(defaultAuto.get("system").isTextual());
        assertFalse(defaultAuto.get("messages").get(0).get("content").get(0).has("cache_control"));

        JsonNode ttl5m =
                serializeRequest(
                        formatter,
                        msgs,
                        List.of(),
                        GenerateOptions.builder()
                                .promptCache(
                                        PromptCacheConfig.autoCache(PromptCacheTtl.FIVE_MINUTES))
                                .build(),
                        null);
        assertEquals("ephemeral", ttl5m.get("cache_control").get("type").asText());
        assertEquals("5m", ttl5m.get("cache_control").get("ttl").asText());

        JsonNode ttl1h =
                serializeRequest(
                        formatter,
                        msgs,
                        List.of(),
                        GenerateOptions.builder()
                                .promptCache(PromptCacheConfig.autoCache(PromptCacheTtl.ONE_HOUR))
                                .build(),
                        null);
        assertEquals("ephemeral", ttl1h.get("cache_control").get("type").asText());
        assertEquals("1h", ttl1h.get("cache_control").get("ttl").asText());
    }

    @Test
    void testManualOnlyAndBlockMessageBreakpointsAcrossRolesAndToolResults() throws Exception {
        AnthropicChatFormatter formatter = new AnthropicChatFormatter();
        Msg system =
                Msg.builder()
                        .role(MsgRole.SYSTEM)
                        .content(
                                List.of(
                                        TextBlock.builder().text("Stable system doc").build(),
                                        TextBlock.builder().text("Dynamic note").build()))
                        .metadata(Map.of(MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS, List.of(0)))
                        .build();
        Msg user =
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(
                                List.of(
                                        TextBlock.builder().text("Static article").build(),
                                        TextBlock.builder().text("Question").build()))
                        .metadata(Map.of(MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS, List.of(0)))
                        .build();
        Msg assistant =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(
                                List.of(
                                        TextBlock.builder().text("Calling tool").build(),
                                        ToolUseBlock.builder()
                                                .id("call_1")
                                                .name("lookup")
                                                .input(Map.of("q", "abc"))
                                                .build(),
                                        ToolUseBlock.builder()
                                                .id("call_2")
                                                .name("lookup")
                                                .input(Map.of("q", "def"))
                                                .build()))
                        .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true))
                        .build();
        Msg toolResult =
                Msg.builder()
                        .role(MsgRole.TOOL)
                        .content(
                                List.of(
                                        ToolResultBlock.of(
                                                "call_1",
                                                "lookup",
                                                TextBlock.builder()
                                                        .text("Large tool output")
                                                        .build()),
                                        ToolResultBlock.of(
                                                "call_2",
                                                "lookup",
                                                TextBlock.builder()
                                                        .text("Followup output")
                                                        .build())))
                        .metadata(Map.of(MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS, List.of(0)))
                        .build();

        GenerateOptions manual1h =
                GenerateOptions.builder()
                        .promptCache(PromptCacheConfig.manualOnly(PromptCacheTtl.ONE_HOUR))
                        .build();

        JsonNode body =
                serializeRequest(
                        formatter,
                        List.of(system, user, assistant, toolResult),
                        List.of(),
                        manual1h,
                        null);

        assertFalse(body.has("cache_control"));

        // System blocks: only index 0 marked with 1h TTL
        JsonNode sysBlocks = body.get("system");
        assertTrue(sysBlocks.isArray());
        assertEquals(2, sysBlocks.size());
        assertEquals("1h", sysBlocks.get(0).get("cache_control").get("ttl").asText());
        assertFalse(sysBlocks.get(1).has("cache_control"));

        // User message: only index 0 marked with 1h TTL
        JsonNode userContent = body.get("messages").get(0).get("content");
        assertEquals("1h", userContent.get(0).get("cache_control").get("ttl").asText());
        assertFalse(userContent.get(1).has("cache_control"));

        // Assistant message: CACHE_CONTROL=true marks last block (call_2 tool_use) with 1h TTL
        JsonNode assistantContent = body.get("messages").get(1).get("content");
        assertFalse(assistantContent.get(0).has("cache_control"));
        assertFalse(assistantContent.get(1).has("cache_control"));
        assertEquals("1h", assistantContent.get(2).get("cache_control").get("ttl").asText());

        // Tool result batch: only index 0 marked with 1h TTL
        JsonNode toolContent = body.get("messages").get(2).get("content");
        assertEquals(2, toolContent.size());
        assertEquals("1h", toolContent.get(0).get("cache_control").get("ttl").asText());
        assertFalse(toolContent.get(1).has("cache_control"));
    }

    @Test
    void testMultiAgentManualAndBlockBreakpointsWithTtl() throws Exception {
        AnthropicMultiAgentFormatter formatter = new AnthropicMultiAgentFormatter();
        Msg sys =
                Msg.builder()
                        .role(MsgRole.SYSTEM)
                        .textContent("Shared coordinator instructions")
                        .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true))
                        .build();
        Msg userHistory =
                Msg.builder()
                        .name("alice")
                        .role(MsgRole.USER)
                        .content(
                                List.of(
                                        TextBlock.builder().text("Stable context").build(),
                                        TextBlock.builder().text("Live turn").build()))
                        .metadata(Map.of(MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS, List.of(0)))
                        .build();
        Msg agentTool =
                Msg.builder()
                        .name("assistant")
                        .role(MsgRole.ASSISTANT)
                        .content(
                                ToolUseBlock.builder()
                                        .id("tu_1")
                                        .name("search")
                                        .input(Map.of("k", "v"))
                                        .build())
                        .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true))
                        .build();

        GenerateOptions opts =
                GenerateOptions.builder()
                        .promptCache(PromptCacheConfig.manualOnly(PromptCacheTtl.FIVE_MINUTES))
                        .build();

        JsonNode body =
                serializeRequest(
                        formatter, List.of(sys, userHistory, agentTool), List.of(), opts, null);

        assertFalse(body.has("cache_control"));
        assertEquals("5m", body.get("system").get(0).get("cache_control").get("ttl").asText());

        // Merged agent conversation: history prefix + block 0 marked, block 1 unmarked
        JsonNode mergedUser = body.get("messages").get(0).get("content");
        int markedCount = 0;
        for (JsonNode block : mergedUser) {
            if (block.has("cache_control")) {
                markedCount++;
                assertEquals("5m", block.get("cache_control").get("ttl").asText());
                assertTrue(block.get("text").asText().contains("Stable context"));
            }
        }
        assertEquals(1, markedCount);

        JsonNode assistantMsg = body.get("messages").get(1).get("content");
        assertEquals("5m", assistantMsg.get(0).get("cache_control").get("ttl").asText());
    }

    @Test
    void testCombinedAutoCacheAndManualBreakpoints() throws Exception {
        AnthropicChatFormatter formatter = new AnthropicChatFormatter();
        Msg sys =
                Msg.builder()
                        .role(MsgRole.SYSTEM)
                        .content(
                                List.of(
                                        TextBlock.builder().text("Cached system").build(),
                                        TextBlock.builder().text("Dynamic timestamp").build()))
                        .metadata(Map.of(MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS, List.of(0)))
                        .build();
        Msg user = Msg.builder().role(MsgRole.USER).textContent("Latest prompt").build();

        GenerateOptions combined =
                GenerateOptions.builder()
                        .promptCache(PromptCacheConfig.autoCache(PromptCacheTtl.ONE_HOUR))
                        .build();

        JsonNode body = serializeRequest(formatter, List.of(sys, user), List.of(), combined, null);

        // Top-level auto-cache + manual block breakpoint both present
        assertEquals("1h", body.get("cache_control").get("ttl").asText());
        assertEquals("1h", body.get("system").get(0).get("cache_control").get("ttl").asText());
        assertFalse(body.get("system").get(1).has("cache_control"));
        // Last user message is NOT auto-tagged when using PromptCacheConfig (top-level handles end)
        assertFalse(body.get("messages").get(0).get("content").get(0).has("cache_control"));
    }

    @Test
    void testPerRequestTtlIsolationWithoutMutatingFormatterState() throws Exception {
        AnthropicChatFormatter formatter = new AnthropicChatFormatter();
        formatter.cacheTtl("5m");

        Msg user1h =
                Msg.builder()
                        .role(MsgRole.USER)
                        .textContent("1h breakpoint")
                        .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true))
                        .build();
        Msg userDefault =
                Msg.builder()
                        .role(MsgRole.USER)
                        .textContent("5m default breakpoint")
                        .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true))
                        .build();

        JsonNode firstReq =
                serializeRequest(
                        formatter,
                        List.of(user1h),
                        List.of(),
                        GenerateOptions.builder()
                                .promptCache(PromptCacheConfig.manualOnly(PromptCacheTtl.ONE_HOUR))
                                .build(),
                        null);
        JsonNode secondReq =
                serializeRequest(formatter, List.of(userDefault), List.of(), null, null);

        assertEquals(
                "1h",
                firstReq.get("messages")
                        .get(0)
                        .get("content")
                        .get(0)
                        .get("cache_control")
                        .get("ttl")
                        .asText());
        assertEquals(
                "5m",
                secondReq
                        .get("messages")
                        .get(0)
                        .get("content")
                        .get(0)
                        .get("cache_control")
                        .get("ttl")
                        .asText());
    }

    @Test
    void testLegacyCacheControlAndOptOutAndConflictRejection() throws Exception {
        List<JsonNode> capturedRequests = new CopyOnWriteArrayList<>();
        HttpServer server = startMockAnthropicServer(capturedRequests);
        try {
            String baseUrl = "http://localhost:" + server.getAddress().getPort();
            AnthropicChatFormatter formatter = spy(new AnthropicChatFormatter());
            AnthropicChatModel model =
                    AnthropicChatModel.builder()
                            .baseUrl(baseUrl)
                            .apiKey("test-key")
                            .modelName(MODEL_NAME)
                            .stream(false)
                            .formatter(formatter)
                            .build();
            Msg sys = Msg.builder().role(MsgRole.SYSTEM).textContent("System").build();
            Msg userOptOut =
                    Msg.builder()
                            .role(MsgRole.USER)
                            .textContent("No cache on this message")
                            .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, false))
                            .build();

            model.stream(
                            List.of(sys, userOptOut),
                            List.of(),
                            GenerateOptions.builder().cacheControl(true).build())
                    .blockLast();

            assertEquals(1, capturedRequests.size());
            JsonNode legacyOptOutBody = capturedRequests.get(0);
            assertTrue(legacyOptOutBody.get("system").get(0).has("cache_control"));
            assertFalse(
                    legacyOptOutBody
                            .get("messages")
                            .get(0)
                            .get("content")
                            .get(0)
                            .has("cache_control"));
            verify(formatter)
                    .applySystemMessage(
                            any(MessageCreateParams.Builder.class),
                            eq(List.of(sys, userOptOut)),
                            eq(true));
            verify(formatter).format(eq(List.of(userOptOut)), any(GenerateOptions.class), eq(1));
            verify(formatter, never()).applyCacheControl(anyList());

            Msg user = Msg.builder().role(MsgRole.USER).textContent("Eligible").build();
            model.stream(
                            List.of(sys, user),
                            List.of(),
                            GenerateOptions.builder().cacheControl(true).build())
                    .blockLast();
            verify(formatter).format(eq(List.of(user)), any(GenerateOptions.class), eq(1));
            verify(formatter, never()).applyCacheControl(anyList());
            assertTrue(
                    capturedRequests
                            .get(1)
                            .path("messages")
                            .get(0)
                            .path("content")
                            .get(0)
                            .has("cache_control"));
        } finally {
            server.stop(0);
        }

        GenerateOptions conflicting =
                GenerateOptions.builder()
                        .cacheControl(true)
                        .promptCache(PromptCacheConfig.autoCache())
                        .build();
        assertThrows(
                IllegalArgumentException.class,
                () -> AnthropicBaseFormatter.validateCacheOptions(conflicting));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        AnthropicToolsHelper.applyOptions(
                                MessageCreateParams.builder().model(MODEL_NAME).maxTokens(128),
                                conflicting,
                                null));
    }

    @Test
    void testAdditionalBodyParamsOverridesTypedCacheControl() throws Exception {
        AnthropicChatFormatter formatter = new AnthropicChatFormatter();
        Msg user = Msg.builder().role(MsgRole.USER).textContent("Hello").build();

        GenerateOptions overrideOpts =
                GenerateOptions.builder()
                        .promptCache(PromptCacheConfig.autoCache(PromptCacheTtl.ONE_HOUR))
                        .additionalBodyParams(
                                Map.of("cache_control", Map.of("type", "ephemeral", "ttl", "5m")))
                        .build();

        JsonNode body = serializeRequest(formatter, List.of(user), List.of(), overrideOpts, null);

        assertEquals("ephemeral", body.get("cache_control").get("type").asText());
        assertEquals("5m", body.get("cache_control").get("ttl").asText());
    }

    @Test
    void testNonStreamingAndStreamingUsageParsingAndNoDoubleCount() throws Exception {
        // 1. Official Qwen4 Anthropic creation response with prompt_tokens_details present
        String createJson =
                """
                {
                  "id": "msg_create_1",
                  "type": "message",
                  "role": "assistant",
                  "model": "qwen3.5-plus",
                  "stop_reason": "end_turn",
                  "content": [{"type": "text", "text": "Created"}],
                  "usage": {
                    "input_tokens": 8,
                    "output_tokens": 128,
                    "cache_read_input_tokens": 0,
                    "cache_creation_input_tokens": 2048,
                    "cache_creation": {
                      "ephemeral_5m_input_tokens": 0,
                      "ephemeral_1h_input_tokens": 2048
                    },
                    "prompt_tokens_details": {
                      "cached_tokens": 0
                    }
                  }
                }
                """;
        Message createMsg = ObjectMappers.jsonMapper().readValue(createJson, Message.class);
        ChatResponse createResp = AnthropicResponseParser.parseMessage(createMsg, Instant.now());
        ChatUsage createUsage = createResp.getUsage();
        assertNotNull(createUsage);
        assertEquals(2056, createUsage.getInputTokens());
        assertEquals(128, createUsage.getOutputTokens());
        assertEquals(0, createUsage.getCachedTokens());
        assertEquals(2048, createUsage.getCacheCreationTokens());
        assertEquals(0, createUsage.getCacheCreation5mTokens());
        assertEquals(2048, createUsage.getCacheCreation1hTokens());

        // 2. Cache hit response where BOTH cache_read_input_tokens and
        // prompt_tokens_details.cached_tokens exist
        String hitJson =
                """
                {
                  "id": "msg_hit_2",
                  "type": "message",
                  "role": "assistant",
                  "model": "qwen3.5-plus",
                  "stop_reason": "end_turn",
                  "content": [{"type": "text", "text": "Hit"}],
                  "usage": {
                    "input_tokens": 12,
                    "output_tokens": 20,
                    "cache_read_input_tokens": 2048,
                    "cache_creation_input_tokens": 0,
                    "cache_creation": {
                      "ephemeral_5m_input_tokens": 0,
                      "ephemeral_1h_input_tokens": 0
                    },
                    "prompt_tokens_details": {
                      "cached_tokens": 2048
                    }
                  }
                }
                """;
        Message hitMsg = ObjectMappers.jsonMapper().readValue(hitJson, Message.class);
        ChatResponse hitResp = AnthropicResponseParser.parseMessage(hitMsg, Instant.now());
        ChatUsage hitUsage = hitResp.getUsage();
        assertEquals(2060, hitUsage.getInputTokens());
        assertEquals(2048, hitUsage.getCachedTokens());
        assertEquals(0, hitUsage.getCacheCreationTokens());

        // 3. Streaming: message_start carries cache_creation breakdown, message_delta omits it
        List<RawMessageStreamEvent> eventsCarryFromStart =
                List.of(
                        parseEvent(
                                """
                                {
                                  "type": "message_start",
                                  "message": {
                                    "id": "msg_stream_1",
                                    "type": "message",
                                    "role": "assistant",
                                    "model": "qwen3.5-plus",
                                    "content": [],
                                    "stop_reason": null,
                                    "usage": {
                                      "input_tokens": 10,
                                      "output_tokens": 1,
                                      "cache_read_input_tokens": 512,
                                      "cache_creation_input_tokens": 1024,
                                      "cache_creation": {
                                        "ephemeral_5m_input_tokens": 1024,
                                        "ephemeral_1h_input_tokens": 0
                                      }
                                    }
                                  }
                                }
                                """),
                        parseEvent(
                                """
                                {
                                  "type": "content_block_delta",
                                  "index": 0,
                                  "delta": {"type": "text_delta", "text": "Hi"}
                                }
                                """),
                        parseEvent(
                                """
                                {
                                  "type": "message_delta",
                                  "delta": {"stop_reason": "end_turn"},
                                  "usage": {"output_tokens": 42}
                                }
                                """));

        List<ChatResponse> streamResponses =
                AnthropicResponseParser.parseStreamEvents(
                                Flux.fromIterable(eventsCarryFromStart), Instant.now())
                        .collectList()
                        .block();
        assertNotNull(streamResponses);
        ChatUsage streamUsage = streamResponses.get(streamResponses.size() - 1).getUsage();
        assertNotNull(streamUsage);
        assertEquals(10 + 512 + 1024, streamUsage.getInputTokens());
        assertEquals(42, streamUsage.getOutputTokens());
        assertEquals(512, streamUsage.getCachedTokens());
        assertEquals(1024, streamUsage.getCacheCreationTokens());
        assertEquals(1024, streamUsage.getCacheCreation5mTokens());
        assertEquals(0, streamUsage.getCacheCreation1hTokens());

        // 4. Streaming: message_delta overrides cache_creation breakdown
        List<RawMessageStreamEvent> eventsDeltaOverride =
                List.of(
                        parseEvent(
                                """
                                {
                                  "type": "message_start",
                                  "message": {
                                    "id": "msg_stream_2",
                                    "type": "message",
                                    "role": "assistant",
                                    "model": "qwen3.5-plus",
                                    "content": [],
                                    "stop_reason": null,
                                    "usage": {
                                      "input_tokens": 5,
                                      "output_tokens": 0,
                                      "cache_read_input_tokens": 0,
                                      "cache_creation_input_tokens": 0
                                    }
                                  }
                                }
                                """),
                        parseEvent(
                                """
                                {
                                  "type": "message_delta",
                                  "delta": {"stop_reason": "end_turn"},
                                  "usage": {
                                    "input_tokens": 5,
                                    "output_tokens": 15,
                                    "cache_read_input_tokens": 256,
                                    "cache_creation_input_tokens": 2048,
                                    "cache_creation": {
                                      "ephemeral_5m_input_tokens": 0,
                                      "ephemeral_1h_input_tokens": 2048
                                    },
                                    "prompt_tokens_details": {
                                      "cached_tokens": 256
                                    }
                                  }
                                }
                                """));
        List<ChatResponse> deltaOverrideResponses =
                AnthropicResponseParser.parseStreamEvents(
                                Flux.fromIterable(eventsDeltaOverride), Instant.now())
                        .collectList()
                        .block();
        assertNotNull(deltaOverrideResponses);
        ChatUsage deltaUsage =
                deltaOverrideResponses.get(deltaOverrideResponses.size() - 1).getUsage();
        assertEquals(5 + 256 + 2048, deltaUsage.getInputTokens());
        assertEquals(15, deltaUsage.getOutputTokens());
        assertEquals(256, deltaUsage.getCachedTokens());
        assertEquals(2048, deltaUsage.getCacheCreationTokens());
        assertEquals(0, deltaUsage.getCacheCreation5mTokens());
        assertEquals(2048, deltaUsage.getCacheCreation1hTokens());
    }

    @Test
    void testEndToEndHttpWireSerializationAndModelValidation() throws Exception {
        List<JsonNode> capturedRequests = new CopyOnWriteArrayList<>();
        HttpServer server = startMockAnthropicServer(capturedRequests);
        try {
            String baseUrl = "http://localhost:" + server.getAddress().getPort();
            AnthropicChatModel model =
                    AnthropicChatModel.builder()
                            .baseUrl(baseUrl)
                            .apiKey("test-key")
                            .modelName(MODEL_NAME)
                            .stream(false)
                            .build();

            Msg sys =
                    Msg.builder()
                            .role(MsgRole.SYSTEM)
                            .content(
                                    List.of(
                                            TextBlock.builder()
                                                    .text("Shared knowledge base")
                                                    .build(),
                                            TextBlock.builder().text("Request note").build()))
                            .metadata(
                                    Map.of(MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS, List.of(0)))
                            .build();
            Msg user = Msg.builder().role(MsgRole.USER).textContent("Summarize").build();

            ChatResponse response =
                    model.stream(
                                    List.of(sys, user),
                                    List.of(),
                                    GenerateOptions.builder()
                                            .promptCache(
                                                    PromptCacheConfig.autoCache(
                                                            PromptCacheTtl.ONE_HOUR))
                                            .build())
                            .blockLast();

            assertNotNull(response);
            assertEquals(1, capturedRequests.size());
            JsonNode req = capturedRequests.get(0);
            assertEquals("ephemeral", req.get("cache_control").get("type").asText());
            assertEquals("1h", req.get("cache_control").get("ttl").asText());
            assertEquals("1h", req.get("system").get(0).get("cache_control").get("ttl").asText());
            assertFalse(req.get("system").get(1).has("cache_control"));

            assertEquals(2056, response.getUsage().getInputTokens());
            assertEquals(2048, response.getUsage().getCacheCreationTokens());
            assertEquals(2048, response.getUsage().getCacheCreation1hTokens());

            // Conflict validation wraps IllegalArgumentException in ModelException in model stream
            ModelException ex =
                    assertThrows(
                            ModelException.class,
                            () ->
                                    model.stream(
                                                    List.of(user),
                                                    List.of(),
                                                    GenerateOptions.builder()
                                                            .cacheControl(true)
                                                            .promptCache(
                                                                    PromptCacheConfig.autoCache())
                                                            .build())
                                            .blockLast());
            assertTrue(ex.getCause() instanceof IllegalArgumentException);

            // Model instance remains unmutated on a plain follow-up request
            model.stream(
                            List.of(Msg.builder().role(MsgRole.USER).textContent("Plain").build()),
                            List.of(),
                            null)
                    .blockLast();
            assertEquals(2, capturedRequests.size());
            assertFalse(capturedRequests.get(1).has("cache_control"));

            // End-to-end streaming SSE verification
            AnthropicChatModel streamingModel =
                    AnthropicChatModel.builder()
                            .baseUrl(baseUrl)
                            .apiKey("test-key")
                            .modelName(MODEL_NAME)
                            .stream(true)
                            .build();
            List<ChatResponse> streamed =
                    streamingModel.stream(
                                    List.of(sys, user),
                                    List.of(),
                                    GenerateOptions.builder()
                                            .promptCache(
                                                    PromptCacheConfig.autoCache(
                                                            PromptCacheTtl.ONE_HOUR))
                                            .build())
                            .collectList()
                            .block();
            assertNotNull(streamed);
            assertEquals(3, capturedRequests.size());
            JsonNode streamReq = capturedRequests.get(2);
            assertTrue(streamReq.path("stream").asBoolean(false));
            assertEquals("1h", streamReq.get("cache_control").get("ttl").asText());
            ChatUsage streamUsage = streamed.get(streamed.size() - 1).getUsage();
            assertNotNull(streamUsage);
            assertEquals(2056, streamUsage.getInputTokens());
            assertEquals(19, streamUsage.getOutputTokens());
            assertEquals(2048, streamUsage.getCacheCreationTokens());
            assertEquals(2048, streamUsage.getCacheCreation1hTokens());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void multiAgentKeepsMarkedPrefixWhenHistoryGrows() throws Exception {
        var formatter = new AnthropicMultiAgentFormatter("Review history\n");
        var options =
                GenerateOptions.builder()
                        .promptCache(PromptCacheConfig.manualOnly(PromptCacheTtl.ONE_HOUR))
                        .build();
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
            JsonNode first =
                    serializeRequest(formatter, List.of(prefix), List.of(), options, null)
                            .path("messages")
                            .get(0)
                            .path("content");
            JsonNode next =
                    serializeRequest(formatter, List.of(prefix, tail), List.of(), options, null)
                            .path("messages")
                            .get(0)
                            .path("content");

            assertEquals(first.get(0), next.get(0));
            assertEquals(
                    "Review history\n<history>\nAlice: Stable context",
                    first.get(0).path("text").asText());
            assertEquals("1h", first.get(0).path("cache_control").path("ttl").asText());
            assertEquals("</history>", first.get(1).path("text").asText());
        }
    }

    @Test
    void sharedMultiAgentFormatterIncludesHistoryPromptForEachRequest() throws Exception {
        var formatter = new AnthropicMultiAgentFormatter("Review history\n");
        var user =
                Msg.builder()
                        .role(MsgRole.USER)
                        .textContent("Stable")
                        .metadata(Map.of(MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS, List.of(0)))
                        .build();
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var delayed =
                new AbstractList<Msg>() {
                    @Override
                    public int size() {
                        return 1;
                    }

                    @Override
                    public Msg get(int index) {
                        entered.countDown();
                        try {
                            assertTrue(resume.await(5, TimeUnit.SECONDS));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(e);
                        }
                        return user;
                    }
                };
        var worker = Executors.newSingleThreadExecutor();
        try {
            var pending = worker.submit(() -> formatter.doFormat(delayed));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var second = formatter.doFormat(List.of(user));
            resume.countDown();
            assertEquals(second, pending.get(5, TimeUnit.SECONDS));
            assertTrue(
                    second.get(0)
                            .content()
                            .asContentBlockParams()
                            .get(0)
                            .asText()
                            .text()
                            .startsWith("Review history\n"));
        } finally {
            resume.countDown();
            worker.shutdownNow();
        }
    }

    @Test
    void nestedFormattingUsesItsOwnTtlAndRestoresTheOuterScope() {
        var outer =
                Msg.builder()
                        .role(MsgRole.USER)
                        .textContent("Outer")
                        .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true))
                        .build();
        var inner =
                Msg.builder()
                        .role(MsgRole.USER)
                        .textContent("Inner")
                        .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true))
                        .build();
        var formatter =
                new AnthropicChatFormatter() {
                    @Override
                    public List<MessageParam> doFormat(List<Msg> msgs) {
                        if (msgs.isEmpty()) {
                            throw new IllegalStateException("Formatting failed");
                        }
                        if (msgs.equals(List.of(outer))) {
                            assertEquals("5m", readTtl(format(List.of(inner))));
                            assertEquals(
                                    "5m",
                                    readTtl(
                                            format(
                                                    List.of(inner),
                                                    GenerateOptions.builder().build())));
                        }
                        return super.doFormat(msgs);
                    }
                };
        formatter.cacheTtl("5m");
        var outerOptions =
                GenerateOptions.builder()
                        .promptCache(PromptCacheConfig.manualOnly(PromptCacheTtl.ONE_HOUR))
                        .build();

        assertEquals("1h", readTtl(formatter.format(List.of(outer), outerOptions)));
        assertThrows(IllegalStateException.class, () -> formatter.format(List.of(), outerOptions));
        assertEquals("5m", readTtl(formatter.doFormat(List.of(inner))));
    }

    private static String readTtl(List<MessageParam> parts) {
        return parts.get(0)
                .content()
                .asContentBlockParams()
                .get(0)
                .asText()
                .cacheControl()
                .orElseThrow()
                .ttl()
                .orElseThrow()
                .asString();
    }

    @Test
    void streamDeltaRecomputesInputAndReplacesTtlBreakdown() throws Exception {
        var start =
                parseEvent(
                        """
                        {"type":"message_start","message":{"id":"msg_1","type":"message",
                         "role":"assistant","model":"qwen4-max","content":[],
                         "usage":{"input_tokens":10,"output_tokens":0,
                         "cache_creation_input_tokens":100,
                         "cache_creation":{"ephemeral_5m_input_tokens":100}}}}
                        """);
        var update =
                parseEvent(
                        """
                        {"type":"message_delta","delta":{},"usage":{"output_tokens":1,
                         "cache_read_input_tokens":1000,
                         "cache_creation":{"ephemeral_1h_input_tokens":200}}}
                        """);
        var finish =
                parseEvent(
                        """
                        {"type":"message_delta","delta":{"stop_reason":"end_turn"},
                         "usage":{"output_tokens":2}}
                        """);
        List<ChatResponse> output =
                AnthropicResponseParser.parseStreamEvents(
                                Flux.just(start, update, finish), Instant.now())
                        .collectList()
                        .block();
        assertNotNull(output);
        assertEquals(2, output.size());
        for (ChatResponse response : output) {
            ChatUsage usage = response.getUsage();
            assertEquals(1210, usage.getInputTokens());
            assertEquals(1000, usage.getCachedTokens());
            assertEquals(200, usage.getCacheCreationTokens());
            assertEquals(0, usage.getCacheCreation5mTokens());
            assertEquals(200, usage.getCacheCreation1hTokens());
        }
    }

    @Test
    void systemPrefixBlocksCombineWithExplicitCacheControlAndTtlBudget() throws Exception {
        List<JsonNode> capturedRequests = new CopyOnWriteArrayList<>();
        HttpServer server = startMockAnthropicServer(capturedRequests);
        try {
            String baseUrl = "http://localhost:" + server.getAddress().getPort();
            AnthropicChatModel model =
                    AnthropicChatModel.builder()
                            .baseUrl(baseUrl)
                            .apiKey("test-key")
                            .modelName(MODEL_NAME)
                            .stream(false)
                            .build();

            Msg splitSys =
                    Msg.builder()
                            .role(MsgRole.SYSTEM)
                            .content(
                                    TextBlock.builder().text("Stable instructions").build(),
                                    TextBlock.builder().text("Volatile clock").build())
                            .metadata(
                                    Map.of(
                                            MessageMetadataKeys.CACHE_CONTROL,
                                            true,
                                            MessageMetadataKeys.SYSTEM_CACHE_PREFIX_BLOCKS,
                                            1))
                            .build();
            Msg u1 =
                    Msg.builder()
                            .role(MsgRole.USER)
                            .textContent("Turn 1")
                            .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true))
                            .build();
            Msg u2 =
                    Msg.builder()
                            .role(MsgRole.ASSISTANT)
                            .textContent("Reply 1")
                            .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true))
                            .build();
            Msg u3 =
                    Msg.builder()
                            .role(MsgRole.USER)
                            .textContent("Turn 2")
                            .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true))
                            .build();

            model.stream(
                            List.of(splitSys, u1, u2, u3),
                            List.of(),
                            GenerateOptions.builder()
                                    .promptCache(
                                            PromptCacheConfig.manualOnly(PromptCacheTtl.ONE_HOUR))
                                    .build())
                    .blockLast();

            Msg blockSys =
                    Msg.builder()
                            .role(MsgRole.SYSTEM)
                            .content(
                                    TextBlock.builder().text("Pinned stable block").build(),
                                    TextBlock.builder().text("Automatic system tail").build())
                            .metadata(
                                    Map.of(MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS, List.of(0)))
                            .build();
            Msg autoTail = Msg.builder().role(MsgRole.USER).textContent("Auto tail").build();
            ToolSchema tool = ToolSchema.builder().name("lookup").description("Lookup").build();

            model.stream(
                            List.of(blockSys, u1, u2, autoTail),
                            List.of(tool),
                            GenerateOptions.builder().cacheControl(true).build())
                    .blockLast();

            assertEquals(2, capturedRequests.size());
            JsonNode ttlReq = capturedRequests.get(0);
            assertEquals(2, ttlReq.path("system").size());
            assertEquals("Stable instructions", ttlReq.path("system").get(0).path("text").asText());
            assertEquals(
                    "1h", ttlReq.path("system").get(0).path("cache_control").path("ttl").asText());
            assertEquals("Volatile clock", ttlReq.path("system").get(1).path("text").asText());
            assertFalse(ttlReq.path("system").get(1).has("cache_control"));
            assertEquals("1h", ttlReq.at("/messages/2/content/0/cache_control/ttl").asText());

            JsonNode budgetReq = capturedRequests.get(1);
            assertEquals("ephemeral", budgetReq.at("/system/0/cache_control/type").asText());
            assertTrue(budgetReq.at("/system/1/cache_control").isMissingNode());
            assertEquals("ephemeral", budgetReq.at("/tools/0/cache_control/type").asText());
            assertEquals(
                    "ephemeral", budgetReq.at("/messages/0/content/0/cache_control/type").asText());
            assertEquals(
                    "ephemeral", budgetReq.at("/messages/1/content/0/cache_control/type").asText());
            assertTrue(budgetReq.at("/messages/2/content/0/cache_control").isMissingNode());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void multiAgentSplitsHarnessTailProjectionWithPromptCacheTtlAndBlockBreakpoints()
            throws Exception {
        var formatter = new AnthropicMultiAgentFormatter("Review history\n");
        var options =
                GenerateOptions.builder()
                        .promptCache(PromptCacheConfig.manualOnly(PromptCacheTtl.ONE_HOUR))
                        .build();
        Msg alice =
                Msg.builder()
                        .role(MsgRole.USER)
                        .name("Alice")
                        .textContent("Pinned prefix")
                        .metadata(Map.of(MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS, List.of(0)))
                        .build();
        Msg bob = Msg.builder().role(MsgRole.USER).name("Bob").textContent("Durable turn").build();
        Msg tail =
                Msg.builder()
                        .role(MsgRole.USER)
                        .textContent("<RUNTIME_STATE>volatile</RUNTIME_STATE>")
                        .metadata(
                                Map.of(
                                        MessageMetadataKeys.CACHE_CONTROL, false,
                                        PromptCacheMetadata.CACHE_CONTROL_PROJECTION, true))
                        .build();

        List<MessageParam> formatted = formatter.format(List.of(alice, bob, tail), options);
        assertEquals(2, formatted.size());
        JsonNode prefixNode = ObjectMappers.jsonMapper().valueToTree(formatted.get(0));
        assertEquals(2, prefixNode.path("content").size());
        assertEquals("1h", prefixNode.at("/content/0/cache_control/ttl").asText());
        assertTrue(prefixNode.at("/content/1/cache_control").isMissingNode());

        JsonNode tailNode = ObjectMappers.jsonMapper().valueToTree(formatted.get(1));
        assertTrue(tailNode.at("/content/0/cache_control").isMissingNode());

        List<MessageParam> mutated =
                formatter.format(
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
        assertEquals(
                ObjectMappers.jsonMapper().writeValueAsString(formatted.get(0)),
                ObjectMappers.jsonMapper().writeValueAsString(mutated.get(0)));
    }

    @Test
    void thinkingOnlyAndIneligibleServerToolSkippedWithHarnessTailExclusionAndTtl() {
        var formatter = new AnthropicChatFormatter();
        Msg keep = Msg.builder().role(MsgRole.USER).textContent("Keep").build();
        Msg keepExplicit = keep.withMetadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true));
        Msg thinking =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(
                                ThinkingBlock.builder().thinking("internal").build(),
                                TextBlock.builder().text("").build())
                        .build();
        Msg serverToolUse =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(
                                ToolUseBlock.builder()
                                        .id("srvtoolu_1")
                                        .name("web_search")
                                        .metadata(Map.of(ToolUseBlock.METADATA_SERVER_TOOL, true))
                                        .build())
                        .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true))
                        .build();
        Msg tail =
                Msg.builder()
                        .role(MsgRole.USER)
                        .textContent("Tail")
                        .metadata(
                                Map.of(
                                        MessageMetadataKeys.CACHE_CONTROL, false,
                                        PromptCacheMetadata.CACHE_CONTROL_PROJECTION, true))
                        .build();

        List<MessageParam> autoFormatted =
                formatter.format(
                        List.of(keep, thinking, serverToolUse, tail),
                        GenerateOptions.builder().cacheControl(true).build());
        assertEquals(4, autoFormatted.size());
        assertEquals(1, countCacheMarkers(autoFormatted.get(0)));
        assertEquals(0, countCacheMarkers(autoFormatted.get(1)));
        assertEquals(0, countCacheMarkers(autoFormatted.get(2)));
        assertEquals(0, countCacheMarkers(autoFormatted.get(3)));

        List<MessageParam> ttlFormatted =
                formatter.format(
                        List.of(keepExplicit, thinking, serverToolUse, tail),
                        GenerateOptions.builder()
                                .promptCache(PromptCacheConfig.manualOnly(PromptCacheTtl.ONE_HOUR))
                                .build());
        assertEquals("1h", readTtl(ttlFormatted));
        assertEquals(0, countCacheMarkers(ttlFormatted.get(1)));
        assertEquals(0, countCacheMarkers(ttlFormatted.get(2)));
        assertEquals(0, countCacheMarkers(ttlFormatted.get(3)));
    }

    private static long countCacheMarkers(MessageParam message) {
        return message.content().asContentBlockParams().stream()
                .filter(block -> block.cacheControl().isPresent())
                .count();
    }

    private static RawMessageStreamEvent parseEvent(String json) throws Exception {
        return ObjectMappers.jsonMapper().readValue(json, RawMessageStreamEvent.class);
    }

    private static HttpServer startMockAnthropicServer(List<JsonNode> capturedRequests)
            throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext(
                "/v1/messages",
                exchange -> {
                    byte[] bodyBytes = exchange.getRequestBody().readAllBytes();
                    JsonNode reqNode = JSON.readTree(bodyBytes);
                    capturedRequests.add(reqNode);
                    boolean isStream = reqNode.path("stream").asBoolean(false);
                    if (isStream) {
                        String sse =
                                "event: message_start\n"
                                    + "data:"
                                    + " {\"type\":\"message_start\",\"message\":{\"id\":\"msg_sse_1\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"qwen3.5-plus\",\"content\":[],\"stop_reason\":null,\"usage\":{\"input_tokens\":8,\"output_tokens\":1,\"cache_read_input_tokens\":0,\"cache_creation_input_tokens\":2048,\"cache_creation\":{\"ephemeral_5m_input_tokens\":0,\"ephemeral_1h_input_tokens\":2048}}}}\n\n"
                                    + "event: content_block_start\n"
                                    + "data:"
                                    + " {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n"
                                    + "event: content_block_delta\n"
                                    + "data:"
                                    + " {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"StreamOK\"}}\n\n"
                                    + "event: content_block_stop\n"
                                    + "data: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
                                    + "event: message_delta\n"
                                    + "data:"
                                    + " {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\",\"stop_sequence\":null},\"usage\":{\"output_tokens\":19}}\n\n"
                                    + "event: message_stop\n"
                                    + "data: {\"type\":\"message_stop\"}\n\n";
                        byte[] out = sse.getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                        exchange.sendResponseHeaders(200, out.length);
                        try (OutputStream os = exchange.getResponseBody()) {
                            os.write(out);
                        }
                        return;
                    }
                    String responseJson =
                            """
                            {
                              "id": "msg_http_1",
                              "type": "message",
                              "role": "assistant",
                              "model": "qwen3.5-plus",
                              "stop_reason": "end_turn",
                              "content": [{"type": "text", "text": "OK"}],
                              "usage": {
                                "input_tokens": 8,
                                "output_tokens": 12,
                                "cache_read_input_tokens": 0,
                                "cache_creation_input_tokens": 2048,
                                "cache_creation": {
                                  "ephemeral_5m_input_tokens": 0,
                                  "ephemeral_1h_input_tokens": 2048
                                }
                              }
                            }
                            """;
                    byte[] out = responseJson.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, out.length);
                    try (OutputStream os = exchange.getResponseBody()) {
                        os.write(out);
                    }
                });
        server.start();
        return server;
    }
}
