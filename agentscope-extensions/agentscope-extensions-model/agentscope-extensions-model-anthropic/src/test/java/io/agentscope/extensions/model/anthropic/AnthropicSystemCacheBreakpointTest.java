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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Request-level verification for Anthropic prompt-caching breakpoints when a compiled leading
 * SYSTEM message contains a stable instruction prefix followed by volatile framework state.
 */
class AnthropicSystemCacheBreakpointTest {

    private static final String MESSAGE_RESPONSE =
            """
            {
              "id": "msg_cache", "type": "message", "role": "assistant",
              "model": "claude-sonnet-4-5-20250929",
              "content": [{"type": "text", "text": "ok"}],
              "stop_reason": "end_turn", "stop_sequence": null,
              "usage": {"input_tokens": 10, "output_tokens": 2}
            }
            """;

    private static final String STREAM_RESPONSE =
            """
            event: message_start
            data: {"type":"message_start","message":{"id":"msg_cache","type":"message","role":"assistant","model":"claude-sonnet-4-5-20250929","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":10,"output_tokens":0}}}

            event: content_block_start
            data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"ok"}}

            event: content_block_stop
            data: {"type":"content_block_stop","index":0}

            event: message_delta
            data: {"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},"usage":{"output_tokens":2}}

            event: message_stop
            data: {"type":"message_stop"}
            """;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private MockWebServer server;

    @BeforeEach
    void setUp() throws IOException {
        server = new MockWebServer();
        server.start();
    }

    @AfterEach
    void tearDown() throws IOException {
        server.shutdown();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesStableSystemBreakpointAcrossVolatileStatusChanges(boolean streaming)
            throws Exception {
        enqueueResponse(streaming);
        enqueueResponse(streaming);

        AnthropicChatModel model =
                AnthropicChatModel.builder()
                        .baseUrl(server.url("/anthropic/").toString())
                        .apiKey("test-api-key")
                        .modelName("claude-sonnet-4-5-20250929")
                        .stream(streaming)
                        .defaultOptions(GenerateOptions.builder().cacheControl(true).build())
                        .build();

        String stableInstructions = "Help with the build.\n\n## Subagents\nStatic guidance.";
        List<Msg> runningMessages =
                toolLoopMessages(
                        stableInstructions,
                        "<context_item kind=\"session_state\" source=\"harness:session-state\">\n"
                                + "Today's date: Monday\n</context_item>\n\n"
                                + "<RUNTIME_STATE>\n### Available agent ids\n- `worker`: Worker\n"
                                + "task-1 status: running\n</RUNTIME_STATE>");
        List<Msg> completedMessages =
                toolLoopMessages(
                        stableInstructions,
                        "<context_item kind=\"session_state\" source=\"harness:session-state\">\n"
                                + "Today's date: Monday\n</context_item>\n\n"
                                + "<RUNTIME_STATE>\n### Available agent ids\n- `worker`: Worker\n"
                                + "task-1 status: completed\n</RUNTIME_STATE>");

        List<ToolSchema> tools =
                List.of(
                        ToolSchema.builder()
                                .name("fetch_records")
                                .description("Fetch dialog records")
                                .parameters(Map.of("type", "object"))
                                .build());

        model.stream(runningMessages, tools, null).collectList().block();
        model.stream(completedMessages, tools, null).collectList().block();

        RecordedRequest firstReq = server.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest secondReq = server.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(firstReq);
        assertNotNull(secondReq);

        JsonNode firstBody = MAPPER.readTree(firstReq.getBody().readUtf8());
        JsonNode secondBody = MAPPER.readTree(secondReq.getBody().readUtf8());

        // Tool breakpoint remains on the tool schema block.
        assertEquals(1, firstBody.path("tools").size());
        assertEquals("ephemeral", firstBody.at("/tools/0/cache_control/type").asText());

        // Stable prefix block stays byte-identical and carries the system cache_control breakpoint.
        assertEquals(2, firstBody.path("system").size());
        assertEquals(2, secondBody.path("system").size());
        assertEquals(stableInstructions, firstBody.at("/system/0/text").asText());
        assertEquals(firstBody.at("/system/0"), secondBody.at("/system/0"));
        assertEquals("ephemeral", firstBody.at("/system/0/cache_control/type").asText());

        // Volatile runtime state follows without a cache_control breakpoint.
        assertTrue(firstBody.at("/system/1/text").asText().contains("status: running"));
        assertTrue(secondBody.at("/system/1/text").asText().contains("status: completed"));
        assertTrue(firstBody.at("/system/1/cache_control").isMissingNode());
        assertTrue(secondBody.at("/system/1/cache_control").isMissingNode());

        // Request body still ends with the tool_result turn, not a synthetic user state turn.
        JsonNode lastMessage =
                firstBody.path("messages").get(firstBody.path("messages").size() - 1);
        assertEquals("user", lastMessage.path("role").asText());
        assertEquals("tool_result", lastMessage.at("/content/0/type").asText());
        assertEquals("ephemeral", lastMessage.at("/content/0/cache_control/type").asText());
    }

    @Test
    void omitsSystemBreakpointsWhenCacheControlIsDisabled() throws Exception {
        enqueueResponse(false);

        AnthropicChatModel model =
                AnthropicChatModel.builder()
                        .baseUrl(server.url("/anthropic/").toString())
                        .apiKey("test-api-key")
                        .modelName("claude-sonnet-4-5-20250929")
                        .stream(false)
                        .build();

        List<Msg> messages =
                toolLoopMessages(
                        "Stable instructions.",
                        "<RUNTIME_STATE>\nstatus: running\n</RUNTIME_STATE>");
        model.stream(messages, null, null).collectList().block();

        RecordedRequest req = server.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(req);
        JsonNode body = MAPPER.readTree(req.getBody().readUtf8());
        assertTrue(body.path("system").isTextual());
        assertEquals(
                "Stable instructions.\n<RUNTIME_STATE>\nstatus: running\n</RUNTIME_STATE>",
                body.path("system").asText());
        assertFalse(body.toString().contains("cache_control"));
    }

    private void enqueueResponse(boolean streaming) {
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setHeader(
                                "Content-Type",
                                streaming ? "text/event-stream" : "application/json")
                        .setBody(streaming ? STREAM_RESPONSE : MESSAGE_RESPONSE));
    }

    private static List<Msg> toolLoopMessages(String stablePrefix, String volatileSuffix) {
        Msg system =
                Msg.builder()
                        .id("harness:system")
                        .role(MsgRole.SYSTEM)
                        .name("system")
                        .content(
                                List.of(
                                        TextBlock.builder().text(stablePrefix).build(),
                                        TextBlock.builder().text(volatileSuffix).build()))
                        .metadata(Map.of(MessageMetadataKeys.SYSTEM_CACHE_PREFIX_BLOCKS, 1))
                        .build();
        Msg user = Msg.builder().role(MsgRole.USER).textContent("compare days").build();
        Msg assistant =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(
                                List.of(
                                        ToolUseBlock.builder()
                                                .id("toolu_1")
                                                .name("fetch_records")
                                                .input(Map.of())
                                                .build()))
                        .build();
        Msg toolResult =
                Msg.builder()
                        .role(MsgRole.TOOL)
                        .content(
                                List.of(
                                        ToolResultBlock.builder()
                                                .id("toolu_1")
                                                .name("fetch_records")
                                                .output(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text("ok")
                                                                        .build()))
                                                .build()))
                        .build();
        return List.of(system, user, assistant, toolResult);
    }
}
