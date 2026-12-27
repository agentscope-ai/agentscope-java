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
import static org.mockito.Mockito.spy;

import com.anthropic.models.messages.CacheControlEphemeral;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.TextBlockParam;
import com.anthropic.models.messages.ToolUnion;
import com.anthropic.models.messages.WebSearchTool20250305;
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
import io.agentscope.extensions.model.anthropic.formatter.AnthropicBaseFormatter;
import io.agentscope.extensions.model.anthropic.formatter.AnthropicChatFormatter;
import io.agentscope.extensions.model.anthropic.tool.AnthropicServerTool;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Verifies end-to-end cache_control placement and 4-breakpoint limits in AnthropicChatModel. */
@Tag("unit")
class AnthropicChatModelCacheControlTest {

    private static final String MESSAGE_RESPONSE =
            """
            {
              "id": "msg_cc", "type": "message", "role": "assistant",
              "model": "claude-sonnet-4-5-20250929",
              "content": [{"type": "text", "text": "Done"}],
              "stop_reason": "end_turn", "stop_sequence": null,
              "usage": {"input_tokens": 10, "output_tokens": 2}
            }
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

    @Test
    void harnessToolLayoutPlacesThreeAutomaticBreakpointsBeforeExcludedTail() throws Exception {
        AnthropicChatModel model = modelBuilder().build();
        List<Msg> messages = harnessLayout(null);
        List<ToolSchema> tools = List.of(tool("read_file"), tool("search_files"));

        JsonNode body =
                captureRequestBody(
                        model,
                        messages,
                        tools,
                        GenerateOptions.builder().cacheControl(true).build());

        assertTrue(body.at("/tools/0/cache_control").isMissingNode());
        assertEquals("ephemeral", body.at("/tools/1/cache_control/type").asText());
        assertEquals("ephemeral", body.at("/system/0/cache_control/type").asText());
        assertEquals(5, body.path("messages").size());
        assertTrue(body.at("/messages/0/content/0/cache_control").isMissingNode());
        assertTrue(body.at("/messages/1/content/0/cache_control").isMissingNode());
        assertTrue(body.at("/messages/2/content/0/cache_control").isMissingNode());
        assertEquals("tool_result", body.at("/messages/3/content/0/type").asText());
        assertEquals("ephemeral", body.at("/messages/3/content/0/cache_control/type").asText());
        assertTrue(body.at("/messages/4/content/0/cache_control").isMissingNode());
        assertEquals(3, countCacheControls(body));
    }

    @Test
    void disabledCacheControlEmitsZeroBreakpointsAndPlainSystemString() throws Exception {
        AnthropicChatModel model = modelBuilder().build();
        List<Msg> messages = harnessLayout(null);
        List<ToolSchema> tools = List.of(tool("read_file"));

        for (GenerateOptions opts :
                new GenerateOptions[] {
                    null, GenerateOptions.builder().cacheControl(false).build()
                }) {
            JsonNode body = captureRequestBody(model, messages, tools, opts);
            assertTrue(body.path("system").isTextual());
            assertEquals(0, countCacheControls(body));
        }
    }

    @Test
    void fourBreakpointGuardrailCountsToolsSystemAndExplicitMessageMarkers() throws Exception {
        AnthropicChatModel model = modelBuilder().build();
        List<Msg> messages =
                List.of(
                        Msg.builder().role(MsgRole.SYSTEM).textContent("System").build(),
                        Msg.builder()
                                .role(MsgRole.USER)
                                .textContent("Explicit 1")
                                .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true))
                                .build(),
                        Msg.builder()
                                .role(MsgRole.ASSISTANT)
                                .textContent("Explicit 2")
                                .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true))
                                .build(),
                        Msg.builder().role(MsgRole.USER).textContent("Trailing unmarked").build());

        JsonNode body =
                captureRequestBody(
                        model,
                        messages,
                        List.of(tool("read_file")),
                        GenerateOptions.builder().cacheControl(true).build());

        assertEquals("ephemeral", body.at("/tools/0/cache_control/type").asText());
        assertEquals("ephemeral", body.at("/system/0/cache_control/type").asText());
        assertEquals("ephemeral", body.at("/messages/0/content/0/cache_control/type").asText());
        assertEquals("ephemeral", body.at("/messages/1/content/0/cache_control/type").asText());
        assertTrue(body.at("/messages/2/content/0/cache_control").isMissingNode());
        assertEquals(4, countCacheControls(body));
    }

    @Test
    void systemExplicitFalseFreesSlotForTrailingConversationMessage() throws Exception {
        AnthropicChatModel model = modelBuilder().build();
        List<Msg> messages =
                List.of(
                        Msg.builder()
                                .role(MsgRole.SYSTEM)
                                .textContent("Volatile system")
                                .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, false))
                                .build(),
                        Msg.builder()
                                .role(MsgRole.USER)
                                .textContent("Explicit 1")
                                .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true))
                                .build(),
                        Msg.builder()
                                .role(MsgRole.ASSISTANT)
                                .textContent("Explicit 2")
                                .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true))
                                .build(),
                        Msg.builder().role(MsgRole.USER).textContent("Trailing unmarked").build());

        JsonNode body =
                captureRequestBody(
                        model,
                        messages,
                        List.of(tool("read_file")),
                        GenerateOptions.builder().cacheControl(true).build());

        assertTrue(body.path("system").isTextual());
        assertEquals("ephemeral", body.at("/tools/0/cache_control/type").asText());
        assertEquals("ephemeral", body.at("/messages/0/content/0/cache_control/type").asText());
        assertEquals("ephemeral", body.at("/messages/1/content/0/cache_control/type").asText());
        assertEquals("ephemeral", body.at("/messages/2/content/0/cache_control/type").asText());
        assertEquals(4, countCacheControls(body));
    }

    @Test
    void customFormatterOverridingOnlySingleArgDoFormatFallsBackToApplyCacheControl()
            throws Exception {
        AnthropicBaseFormatter legacyCustomFormatter =
                new AnthropicChatFormatter() {
                    @Override
                    public List<MessageParam> doFormat(List<Msg> msgs) {
                        return messageConverter.convert(msgs);
                    }
                };
        AnthropicChatModel model = modelBuilder().formatter(legacyCustomFormatter).build();
        List<Msg> messages =
                List.of(
                        Msg.builder().role(MsgRole.SYSTEM).textContent("System").build(),
                        Msg.builder().role(MsgRole.USER).textContent("First").build(),
                        Msg.builder()
                                .role(MsgRole.USER)
                                .textContent("Excluded in metadata")
                                .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, false))
                                .build());

        JsonNode body =
                captureRequestBody(
                        model,
                        messages,
                        null,
                        GenerateOptions.builder().cacheControl(true).build());

        assertEquals("ephemeral", body.at("/system/0/cache_control/type").asText());
        assertTrue(body.at("/messages/0/content/0/cache_control").isMissingNode());
        assertEquals("ephemeral", body.at("/messages/1/content/0/cache_control/type").asText());
    }

    @Test
    void explicitMessageBreakpointsDisplaceAutomaticSystemThenTool() throws Exception {
        var model = modelBuilder().build();
        GenerateOptions options = GenerateOptions.builder().cacheControl(true).build();
        JsonNode threeExplicit =
                captureRequestBody(model, explicitMessages(3), List.of(tool("read_file")), options);
        assertTrue(threeExplicit.path("system").isTextual());
        assertEquals("ephemeral", threeExplicit.at("/tools/0/cache_control/type").asText());
        assertEquals(4, countCacheControls(threeExplicit));

        JsonNode fourExplicit =
                captureRequestBody(model, explicitMessages(4), List.of(tool("read_file")), options);
        assertTrue(fourExplicit.path("system").isTextual());
        assertTrue(fourExplicit.at("/tools/0/cache_control").isMissingNode());
        assertEquals(4, countCacheControls(fourExplicit));
    }

    @Test
    void countsServerToolAndTopLevelBreakpoints() throws Exception {
        var serverTool =
                AnthropicServerTool.of(
                        ToolUnion.ofWebSearchTool20250305(
                                WebSearchTool20250305.builder()
                                        .cacheControl(CacheControlEphemeral.builder().build())
                                        .build()));
        var model = modelBuilder().addServerTool(serverTool).build();
        GenerateOptions options =
                GenerateOptions.builder()
                        .cacheControl(true)
                        .additionalBodyParams(Map.of("cache_control", Map.of("type", "ephemeral")))
                        .build();
        var messages = explicitMessages(1);
        messages.add(Msg.builder().role(MsgRole.USER).textContent("Automatic candidate").build());
        JsonNode body = captureRequestBody(model, messages, List.of(tool("read_file")), options);
        assertTrue(body.path("system").isTextual());
        assertEquals("ephemeral", body.at("/cache_control/type").asText());
        assertEquals("ephemeral", body.at("/tools/0/cache_control/type").asText());
        assertEquals("ephemeral", body.at("/tools/1/cache_control/type").asText());
        assertEquals("ephemeral", body.at("/messages/0/content/0/cache_control/type").asText());
        assertTrue(body.at("/messages/1/content/0/cache_control").isMissingNode());
        assertEquals(4, countCacheControls(body));
    }

    @Test
    void forwardsFiveSuppliedBreakpointsWithoutAutomaticallyAddingMore() throws Exception {
        var model = modelBuilder().build();
        for (boolean automatic : new boolean[] {false, true}) {
            JsonNode body =
                    captureRequestBody(
                            model,
                            explicitMessages(5),
                            List.of(tool("read_file")),
                            GenerateOptions.builder().cacheControl(automatic).build());
            assertTrue(body.path("system").isTextual());
            assertTrue(body.at("/tools/0/cache_control").isMissingNode());
            assertEquals(5, countCacheControls(body));
        }
    }

    @Test
    void countsOnlyValidAdditionalCacheControlObjects() throws Exception {
        var model = modelBuilder().build();
        JsonNode body =
                captureRequestBody(
                        model,
                        explicitMessages(2),
                        List.of(tool("read_file")),
                        GenerateOptions.builder()
                                .cacheControl(true)
                                .additionalBodyParams(Map.of("cache_control", false))
                                .build());
        assertTrue(body.at("/cache_control").isBoolean());
        assertEquals("ephemeral", body.at("/system/0/cache_control/type").asText());
        assertEquals("ephemeral", body.at("/tools/0/cache_control/type").asText());
    }

    @Test
    void keepsExplicitSystemBlocksSuppliedByASubclassWhenOverBudget() throws Exception {
        var custom =
                new AnthropicChatFormatter() {
                    @Override
                    public void applyOptions(
                            MessageCreateParams.Builder request,
                            GenerateOptions options,
                            GenerateOptions defaults) {
                        super.applyOptions(request, options, defaults);
                        var marker = CacheControlEphemeral.builder().build();
                        request.systemOfTextBlockParams(
                                List.of(
                                        TextBlockParam.builder()
                                                .text("First")
                                                .cacheControl(marker)
                                                .build(),
                                        TextBlockParam.builder()
                                                .text("Second")
                                                .cacheControl(marker)
                                                .build()));
                    }
                };
        JsonNode body =
                captureRequestBody(
                        modelBuilder().formatter(custom).build(),
                        explicitMessages(3),
                        List.of(tool("read_file")),
                        GenerateOptions.builder().cacheControl(true).build());
        assertEquals("First", body.at("/system/0/text").asText());
        assertEquals("Second", body.at("/system/1/text").asText());
        assertEquals("ephemeral", body.at("/system/0/cache_control/type").asText());
        assertEquals("ephemeral", body.at("/system/1/cache_control/type").asText());
        assertTrue(body.at("/tools/0/cache_control").isMissingNode());
        assertEquals(5, countCacheControls(body));
    }

    @Test
    void spyRetainsStandardConversationBreakpoints() throws Exception {
        var model = modelBuilder().formatter(spy(new AnthropicChatFormatter())).build();
        JsonNode body =
                captureRequestBody(
                        model,
                        explicitMessages(1),
                        null,
                        GenerateOptions.builder().cacheControl(false).build());
        assertEquals("ephemeral", body.at("/messages/0/content/0/cache_control/type").asText());
    }

    @Test
    void scopedOverrideTakesPrecedenceOverLegacyHook() throws Exception {
        var custom =
                new AnthropicChatFormatter() {
                    @Override
                    public List<MessageParam> format(List<Msg> msgs) {
                        return List.of(MessageParam.ofUser("Legacy format"));
                    }

                    @Override
                    protected List<MessageParam> doFormat(List<Msg> msgs, GenerateOptions options) {
                        return List.of(MessageParam.ofUser("Scoped format"));
                    }
                };
        JsonNode body =
                captureRequestBody(
                        modelBuilder().formatter(custom).build(),
                        explicitMessages(1),
                        null,
                        GenerateOptions.builder().cacheControl(true).build());
        assertEquals("Scoped format", body.at("/messages/0/content").asText());
    }

    @Test
    void customFormatterStillCallsBothPublicHooks() throws Exception {
        var custom =
                new AnthropicChatFormatter() {
                    @Override
                    public List<MessageParam> format(List<Msg> msgs) {
                        return List.of(MessageParam.ofUser("Custom public format"));
                    }

                    @Override
                    public List<MessageParam> applyCacheControl(List<MessageParam> messages) {
                        assertEquals("Custom public format", messages.get(0).content().asString());
                        return List.of(MessageParam.ofUser("Custom cache policy"));
                    }
                };
        JsonNode body =
                captureRequestBody(
                        modelBuilder().formatter(custom).build(),
                        explicitMessages(1),
                        null,
                        GenerateOptions.builder().cacheControl(true).build());
        assertEquals("Custom cache policy", body.at("/messages/0/content").asText());
    }

    private static List<Msg> explicitMessages(int count) {
        var messages = new ArrayList<Msg>();
        messages.add(Msg.builder().role(MsgRole.SYSTEM).textContent("System").build());
        for (int i = 0; i < count; i++) {
            messages.add(
                    Msg.builder()
                            .role(MsgRole.USER)
                            .textContent("Explicit " + i)
                            .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true))
                            .build());
        }
        return messages;
    }

    private AnthropicChatModel.Builder modelBuilder() {
        return AnthropicChatModel.builder()
                .baseUrl(server.url("/anthropic/").toString())
                .apiKey("test-api-key")
                .modelName("claude-sonnet-4-5-20250929")
                .stream(false);
    }

    private JsonNode captureRequestBody(
            AnthropicChatModel model,
            List<Msg> messages,
            List<ToolSchema> tools,
            GenerateOptions options)
            throws Exception {
        server.enqueue(
                new MockResponse()
                        .setHeader("Content-Type", "application/json")
                        .setBody(MESSAGE_RESPONSE));
        model.stream(messages, tools, options).collectList().block(Duration.ofSeconds(10));
        RecordedRequest request = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(request);
        assertFalse(request.getBody().size() == 0);
        return MAPPER.readTree(request.getBody().readUtf8());
    }

    private static List<Msg> harnessLayout(Boolean systemCacheControl) {
        Map<String, Object> sysMeta =
                systemCacheControl == null
                        ? Map.of()
                        : Map.of(MessageMetadataKeys.CACHE_CONTROL, systemCacheControl);
        return List.of(
                Msg.builder()
                        .role(MsgRole.SYSTEM)
                        .textContent("System instructions")
                        .metadata(sysMeta)
                        .build(),
                Msg.builder()
                        .role(MsgRole.USER)
                        .textContent("<available_skills>skill-a</available_skills>")
                        .build(),
                Msg.builder().role(MsgRole.USER).textContent("Check weather").build(),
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
                Msg.builder()
                        .role(MsgRole.USER)
                        .textContent("<RUNTIME_STATE>session</RUNTIME_STATE>")
                        .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, false))
                        .build());
    }

    private static ToolSchema tool(String name) {
        return ToolSchema.builder()
                .name(name)
                .description("Tool " + name)
                .parameters(Map.of("type", "object"))
                .build();
    }

    private static int countCacheControls(JsonNode request) {
        int count = request.hasNonNull("cache_control") ? 1 : 0;
        count += countBlockMarkers(request.path("tools"));
        count += countBlockMarkers(request.path("system"));
        for (JsonNode message : request.path("messages")) {
            count += countBlockMarkers(message.path("content"));
        }
        return count;
    }

    private static int countBlockMarkers(JsonNode blocks) {
        int count = 0;
        for (JsonNode block : blocks) {
            if (block.hasNonNull("cache_control")) {
                count++;
            }
        }
        return count;
    }
}
