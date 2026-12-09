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
package io.agentscope.extensions.model.anthropic.formatter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.anthropic.core.JsonValue;
import com.anthropic.models.messages.CacheControlEphemeral;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.ImageBlockParam;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.TextBlockParam;
import com.anthropic.models.messages.ThinkingBlockParam;
import com.anthropic.models.messages.ToolUseBlockParam;
import io.agentscope.core.internal.PromptCacheMetadata;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Tests for prompt caching (cache_control) support in the Anthropic formatter.
 */
class AnthropicCacheControlTest {

    private AnthropicChatFormatter formatter;

    @BeforeEach
    void setUp() {
        formatter = new AnthropicChatFormatter();
    }

    private static Msg userMsg(String text) {
        return Msg.builder().role(MsgRole.USER).textContent(text).build();
    }

    private static boolean lastBlockHasCacheControl(MessageParam param) {
        if (!param.content().isContentBlockParams()) {
            return false;
        }
        List<ContentBlockParam> blocks = param.content().asContentBlockParams();
        ContentBlockParam last = blocks.get(blocks.size() - 1);
        if (last.isText()) {
            return last.asText().cacheControl().isPresent();
        }
        if (last.isToolResult()) {
            return last.asToolResult().cacheControl().isPresent();
        }
        if (last.isToolUse()) {
            return last.asToolUse().cacheControl().isPresent();
        }
        return false;
    }

    private static MessageCreateParams.Builder createBuilder() {
        return MessageCreateParams.builder()
                .model("claude-sonnet-4-5-20250929")
                .maxTokens(1024)
                .addMessage(MessageParam.ofUser("test"));
    }

    @Nested
    @DisplayName("applyCacheControl - automatic strategy")
    class ApplyCacheControlTest {

        @Test
        @DisplayName("should add cache_control to the last message only")
        void lastMessageOnly() {
            List<MessageParam> formatted =
                    formatter.format(
                            List.of(
                                    userMsg("First"),
                                    Msg.builder()
                                            .role(MsgRole.ASSISTANT)
                                            .textContent("Answer")
                                            .build(),
                                    userMsg("Second")));

            List<MessageParam> result = formatter.applyCacheControl(formatted);

            assertEquals(3, result.size());
            assertFalse(lastBlockHasCacheControl(result.get(0)));
            assertFalse(lastBlockHasCacheControl(result.get(1)));
            assertTrue(lastBlockHasCacheControl(result.get(2)));
        }

        @Test
        @DisplayName("should handle string content by wrapping into a text block")
        void stringContent() {
            MessageParam stringParam = MessageParam.ofUser("plain string content");

            List<MessageParam> result = formatter.applyCacheControl(List.of(stringParam));

            MessageParam marked = result.get(0);
            assertTrue(marked.content().isContentBlockParams());
            assertTrue(lastBlockHasCacheControl(marked));
            assertEquals(
                    "plain string content",
                    marked.content().asContentBlockParams().get(0).asText().text());
        }

        @Test
        @DisplayName("should handle empty message list")
        void emptyList() {
            List<MessageParam> result = formatter.applyCacheControl(List.of());
            assertTrue(result.isEmpty());
        }

        @Test
        void marksNativeSystemTextWithoutChangingItsRole() {
            var marked =
                    formatter
                            .applyCacheControl(List.of(MessageParam.ofSystem("system prompt")))
                            .get(0);
            assertTrue(marked.isSystem());
            assertEquals("system prompt", marked.asSystem().content().asBlocks().get(0).text());
            assertTrue(lastBlockHasCacheControl(marked));
        }

        @Test
        @DisplayName("should mark image block when it is the last block")
        void imageBlockMarked() {
            MessageParam imageParam =
                    MessageParam.ofUserOfContentBlockParams(
                            List.of(
                                    ContentBlockParam.ofImage(
                                            ImageBlockParam.builder()
                                                    .urlSource("https://example.com/a.png")
                                                    .build())));

            List<MessageParam> result = formatter.applyCacheControl(List.of(imageParam));

            ContentBlockParam block = result.get(0).content().asContentBlockParams().get(0);
            assertTrue(block.asImage().cacheControl().isPresent());
        }

        @Test
        @DisplayName("should mark tool_use block when it is the last block")
        void toolUseBlockMarked() {
            MessageParam toolUseParam =
                    MessageParam.ofAssistantOfContentBlockParams(
                            List.of(
                                    ContentBlockParam.ofToolUse(
                                            ToolUseBlockParam.builder()
                                                    .id("call_1")
                                                    .name("search")
                                                    .input(JsonValue.from(Map.of()))
                                                    .build())));

            List<MessageParam> result = formatter.applyCacheControl(List.of(toolUseParam));

            ContentBlockParam block = result.get(0).content().asContentBlockParams().get(0);
            assertTrue(block.asToolUse().cacheControl().isPresent());
        }

        @Test
        @DisplayName("should mark tool_result block when it is the last block")
        void toolResultBlockMarked() {
            Msg toolMsg =
                    Msg.builder()
                            .role(MsgRole.TOOL)
                            .content(
                                    List.of(
                                            ToolResultBlock.builder()
                                                    .id("call_1")
                                                    .name("search")
                                                    .output(
                                                            TextBlock.builder()
                                                                    .text("result data")
                                                                    .build())
                                                    .build()))
                            .build();

            List<MessageParam> result =
                    formatter.applyCacheControl(formatter.format(List.of(toolMsg)));

            ContentBlockParam block = result.get(0).content().asContentBlockParams().get(0);
            assertTrue(block.asToolResult().cacheControl().isPresent());
        }

        @Test
        @DisplayName("should skip trailing non-cacheable block and mark the previous one")
        void skipsTrailingNonCacheableBlock() {
            MessageParam param =
                    MessageParam.ofAssistantOfContentBlockParams(
                            List.of(
                                    ContentBlockParam.ofText(
                                            TextBlockParam.builder().text("Answer").build()),
                                    ContentBlockParam.ofThinking(
                                            ThinkingBlockParam.builder()
                                                    .thinking("reasoning...")
                                                    .signature("sig")
                                                    .build())));

            List<MessageParam> result = formatter.applyCacheControl(List.of(param));

            List<ContentBlockParam> blocks = result.get(0).content().asContentBlockParams();
            // Thinking block (last) cannot carry cache_control; the text block before it is marked
            assertTrue(blocks.get(0).asText().cacheControl().isPresent());
            assertTrue(blocks.get(1).isThinking());
        }

        @Test
        @DisplayName("should leave message unchanged when no block supports cache_control")
        void noCacheableBlock() {
            MessageParam thinkingOnly =
                    MessageParam.ofAssistantOfContentBlockParams(
                            List.of(
                                    ContentBlockParam.ofThinking(
                                            ThinkingBlockParam.builder()
                                                    .thinking("reasoning...")
                                                    .signature("sig")
                                                    .build())));

            List<MessageParam> messages = List.of(thinkingOnly);
            List<MessageParam> result = formatter.applyCacheControl(messages);

            // Same list returned; the thinking block stays unmarked
            assertTrue(
                    result.get(0)
                            .content()
                            .asContentBlockParams()
                            .get(0)
                            .asThinking()
                            .thinking()
                            .equals("reasoning..."));
            assertEquals(messages, result);
        }
    }

    @Nested
    @DisplayName("applySystemMessage with cache control")
    class SystemMessageTest {

        private static Msg systemMsg() {
            return Msg.builder().role(MsgRole.SYSTEM).textContent("You are helpful.").build();
        }

        @Test
        @DisplayName("should send system as cached text block when enabled")
        void systemCachedWhenEnabled() {
            MessageCreateParams.Builder builder = createBuilder();

            formatter.applySystemMessage(builder, List.of(systemMsg()), true);

            MessageCreateParams params = builder.build();
            assertTrue(params.system().isPresent());
            assertTrue(params.system().get().isTextBlockParams());
            List<TextBlockParam> blocks = params.system().get().asTextBlockParams();
            assertEquals(1, blocks.size());
            assertEquals("You are helpful.", blocks.get(0).text());
            assertTrue(blocks.get(0).cacheControl().isPresent());
        }

        @Test
        @DisplayName("should send system as plain string when disabled")
        void systemPlainWhenDisabled() {
            MessageCreateParams.Builder builder = createBuilder();

            formatter.applySystemMessage(builder, List.of(systemMsg()), false);

            MessageCreateParams params = builder.build();
            assertTrue(params.system().isPresent());
            assertTrue(params.system().get().isString());
            assertEquals("You are helpful.", params.system().get().asString());
        }

        @Test
        @DisplayName("should preserve stable cache breakpoint when system has volatile suffix")
        void splitSystemPrefixCachesOnlyStableBlock() {
            Msg running =
                    Msg.builder()
                            .role(MsgRole.SYSTEM)
                            .content(
                                    List.of(
                                            TextBlock.builder()
                                                    .text("Stable instructions.")
                                                    .build(),
                                            TextBlock.builder()
                                                    .text(
                                                            "<RUNTIME_STATE>\n"
                                                                    + "status: running\n"
                                                                    + "</RUNTIME_STATE>")
                                                    .build()))
                            .metadata(Map.of(MessageMetadataKeys.SYSTEM_CACHE_PREFIX_BLOCKS, 1))
                            .build();
            Msg completed =
                    Msg.builder()
                            .role(MsgRole.SYSTEM)
                            .content(
                                    List.of(
                                            TextBlock.builder()
                                                    .text("Stable instructions.")
                                                    .build(),
                                            TextBlock.builder()
                                                    .text(
                                                            "<RUNTIME_STATE>\n"
                                                                    + "status: completed\n"
                                                                    + "</RUNTIME_STATE>")
                                                    .build()))
                            .metadata(Map.of(MessageMetadataKeys.SYSTEM_CACHE_PREFIX_BLOCKS, 1))
                            .build();

            MessageCreateParams.Builder runningBuilder = createBuilder();
            formatter.applySystemMessage(runningBuilder, List.of(running), true);
            List<TextBlockParam> runningBlocks =
                    runningBuilder.build().system().get().asTextBlockParams();

            MessageCreateParams.Builder completedBuilder = createBuilder();
            formatter.applySystemMessage(completedBuilder, List.of(completed), true);
            List<TextBlockParam> completedBlocks =
                    completedBuilder.build().system().get().asTextBlockParams();

            assertEquals(2, runningBlocks.size());
            assertEquals(2, completedBlocks.size());
            assertEquals("Stable instructions.", runningBlocks.get(0).text());
            assertEquals(runningBlocks.get(0), completedBlocks.get(0));
            assertTrue(runningBlocks.get(0).cacheControl().isPresent());
            assertFalse(runningBlocks.get(1).cacheControl().isPresent());
            assertTrue(runningBlocks.get(1).text().contains("status: running"));
            assertTrue(completedBlocks.get(1).text().contains("status: completed"));
            assertFalse(completedBlocks.get(1).cacheControl().isPresent());
        }

        @Test
        @DisplayName("should apply configured cache TTL only to the stable system prefix block")
        void splitSystemPrefixPreservesCacheTtl() {
            formatter.cacheTtl("1h");
            Msg system =
                    Msg.builder()
                            .role(MsgRole.SYSTEM)
                            .content(
                                    List.of(
                                            TextBlock.builder()
                                                    .text("Stable instructions.")
                                                    .build(),
                                            TextBlock.builder().text("Volatile state.").build()))
                            .metadata(Map.of(MessageMetadataKeys.SYSTEM_CACHE_PREFIX_BLOCKS, 1))
                            .build();

            MessageCreateParams.Builder builder = createBuilder();
            formatter.applySystemMessage(builder, List.of(system), true);
            List<TextBlockParam> blocks = builder.build().system().get().asTextBlockParams();

            assertEquals(2, blocks.size());
            assertEquals("1h", blocks.get(0).cacheControl().get().ttl().get().asString());
            assertFalse(blocks.get(1).cacheControl().isPresent());
        }

        @Test
        @DisplayName("should keep plain multi-block system as single cached block without metadata")
        void multiBlockSystemWithoutPrefixMetadataStaysSingleCachedBlock() {
            Msg system =
                    Msg.builder()
                            .role(MsgRole.SYSTEM)
                            .content(
                                    List.of(
                                            TextBlock.builder().text("Part one.").build(),
                                            TextBlock.builder().text("Part two.").build()))
                            .build();

            MessageCreateParams.Builder builder = createBuilder();
            formatter.applySystemMessage(builder, List.of(system), true);
            List<TextBlockParam> blocks = builder.build().system().get().asTextBlockParams();

            assertEquals(1, blocks.size());
            assertEquals("Part one.\nPart two.", blocks.get(0).text());
            assertTrue(blocks.get(0).cacheControl().isPresent());
        }

        @Test
        @DisplayName("should fall back to single cached block when prefix block count is invalid")
        void invalidPrefixBlockCountFallsBackToSingleBlock() {
            Msg system =
                    Msg.builder()
                            .role(MsgRole.SYSTEM)
                            .content(
                                    List.of(
                                            TextBlock.builder().text("Part one.").build(),
                                            TextBlock.builder().text("Part two.").build()))
                            .metadata(Map.of(MessageMetadataKeys.SYSTEM_CACHE_PREFIX_BLOCKS, 2))
                            .build();

            MessageCreateParams.Builder builder = createBuilder();
            formatter.applySystemMessage(builder, List.of(system), true);
            List<TextBlockParam> blocks = builder.build().system().get().asTextBlockParams();

            assertEquals(1, blocks.size());
            assertEquals("Part one.\nPart two.", blocks.get(0).text());
            assertTrue(blocks.get(0).cacheControl().isPresent());
        }

        @Test
        @DisplayName("should omit system cache breakpoint when prefix block count is zero")
        void zeroPrefixBlockCountSkipsSystemBreakpoint() {
            Msg volatileOnly =
                    Msg.builder()
                            .role(MsgRole.SYSTEM)
                            .textContent("<RUNTIME_STATE>\nstatus: running\n</RUNTIME_STATE>")
                            .metadata(Map.of(MessageMetadataKeys.SYSTEM_CACHE_PREFIX_BLOCKS, 0))
                            .build();

            MessageCreateParams.Builder builder = createBuilder();
            formatter.applySystemMessage(builder, List.of(volatileOnly), true);
            List<TextBlockParam> blocks = builder.build().system().get().asTextBlockParams();

            assertEquals(1, blocks.size());
            assertTrue(blocks.get(0).text().contains("status: running"));
            assertFalse(blocks.get(0).cacheControl().isPresent());
        }

        @Test
        @DisplayName("should emit plain string when split system has cache control disabled")
        void splitSystemPlainWhenDisabled() {
            Msg system =
                    Msg.builder()
                            .role(MsgRole.SYSTEM)
                            .content(
                                    List.of(
                                            TextBlock.builder()
                                                    .text("Stable instructions.")
                                                    .build(),
                                            TextBlock.builder().text("Volatile state.").build()))
                            .metadata(Map.of(MessageMetadataKeys.SYSTEM_CACHE_PREFIX_BLOCKS, 1))
                            .build();

            MessageCreateParams.Builder builder = createBuilder();
            formatter.applySystemMessage(builder, List.of(system), false);

            MessageCreateParams params = builder.build();
            assertTrue(params.system().isPresent());
            assertTrue(params.system().get().isString());
            assertEquals("Stable instructions.\nVolatile state.", params.system().get().asString());
        }
    }

    @Nested
    @DisplayName("applyTools with cache control")
    class ToolsCacheControlTest {

        private static ToolSchema toolSchema(String name) {
            return ToolSchema.builder()
                    .name(name)
                    .description("Tool " + name)
                    .parameters(Map.of("type", "object"))
                    .build();
        }

        @Test
        @DisplayName("should mark only the last tool definition when enabled")
        void lastToolMarkedWhenEnabled() {
            MessageCreateParams.Builder builder = createBuilder();
            GenerateOptions options = GenerateOptions.builder().cacheControl(true).build();

            AnthropicToolsHelper.applyTools(
                    builder, List.of(toolSchema("tool1"), toolSchema("tool2")), options);

            MessageCreateParams params = builder.build();
            assertTrue(params.tools().isPresent());
            var tools = params.tools().get();
            assertEquals(2, tools.size());
            assertFalse(tools.get(0).asTool().cacheControl().isPresent());
            assertTrue(tools.get(1).asTool().cacheControl().isPresent());
        }

        @Test
        @DisplayName("should not mark tools when disabled")
        void noToolMarkedWhenDisabled() {
            MessageCreateParams.Builder builder = createBuilder();
            GenerateOptions options = GenerateOptions.builder().build();

            AnthropicToolsHelper.applyTools(
                    builder, List.of(toolSchema("tool1"), toolSchema("tool2")), options);

            MessageCreateParams params = builder.build();
            assertTrue(params.tools().isPresent());
            var tools = params.tools().get();
            assertFalse(tools.get(0).asTool().cacheControl().isPresent());
            assertFalse(tools.get(1).asTool().cacheControl().isPresent());
        }
    }

    @Nested
    @DisplayName("cacheTtl configuration")
    class CacheTtlTest {

        private static Msg systemMsg() {
            return Msg.builder().role(MsgRole.SYSTEM).textContent("You are helpful.").build();
        }

        @Test
        @DisplayName("system prompt cache_control carries configured ttl")
        void systemCacheTtlApplied() {
            formatter.cacheTtl("1h");
            MessageCreateParams.Builder builder = createBuilder();

            formatter.applySystemMessage(builder, List.of(systemMsg()), true);

            MessageCreateParams params = builder.build();
            List<TextBlockParam> blocks = params.system().get().asTextBlockParams();
            assertTrue(blocks.get(0).cacheControl().isPresent());
            assertTrue(blocks.get(0).cacheControl().get().ttl().isPresent());
            assertEquals("1h", blocks.get(0).cacheControl().get().ttl().get().asString());
        }

        @Test
        @DisplayName("message cache_control carries configured ttl")
        void messageCacheTtlApplied() {
            formatter.cacheTtl("1h");
            List<MessageParam> formatted = formatter.format(List.of(userMsg("Hello")));

            List<MessageParam> result = formatter.applyCacheControl(formatted);

            List<ContentBlockParam> blocks = result.get(0).content().asContentBlockParams();
            ContentBlockParam lastBlock = blocks.get(blocks.size() - 1);
            CacheControlEphemeral cc = lastBlock.asText().cacheControl().get();
            assertTrue(cc.ttl().isPresent());
            assertEquals("1h", cc.ttl().get().asString());
        }

        @Test
        @DisplayName("tool cache_control carries configured ttl via formatter")
        void toolCacheTtlAppliedViaFormatter() {
            formatter.cacheTtl("1h");
            MessageCreateParams.Builder builder = createBuilder();
            GenerateOptions options = GenerateOptions.builder().cacheControl(true).build();
            formatter.applyOptions(builder, options, null);
            formatter.applyTools(
                    builder,
                    List.of(
                            ToolSchema.builder()
                                    .name("tool1")
                                    .description("Tool 1")
                                    .parameters(Map.of("type", "object"))
                                    .build()));

            MessageCreateParams params = builder.build();
            var tools = params.tools().get();
            CacheControlEphemeral cc = tools.get(0).asTool().cacheControl().get();
            assertTrue(cc.ttl().isPresent());
            assertEquals("1h", cc.ttl().get().asString());
        }

        @Test
        @DisplayName("default cache_control has no ttl (5m ephemeral)")
        void defaultNoTtl() {
            MessageCreateParams.Builder builder = createBuilder();
            formatter.applySystemMessage(builder, List.of(systemMsg()), true);

            MessageCreateParams params = builder.build();
            List<TextBlockParam> blocks = params.system().get().asTextBlockParams();
            assertTrue(blocks.get(0).cacheControl().isPresent());
            assertFalse(blocks.get(0).cacheControl().get().ttl().isPresent());
        }
    }

    @Nested
    @DisplayName("request-scoped formatting and Msg.metadata CACHE_CONTROL")
    class RequestScopedCacheControlTest {

        private static Msg msgWithCache(MsgRole role, String text, Boolean cacheControl) {
            Map<String, Object> metadata = new HashMap<>();
            if (cacheControl != null) {
                metadata.put(MessageMetadataKeys.CACHE_CONTROL, cacheControl);
            }
            return Msg.builder().role(role).textContent(text).metadata(metadata).build();
        }

        private static List<Msg> harnessConversationMessages() {
            return List.of(
                    userMsg("<available_skills>skill-a</available_skills>"),
                    userMsg("Check weather"),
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
                    msgWithCache(MsgRole.USER, "<RUNTIME_STATE>session</RUNTIME_STATE>", false));
        }

        @Test
        @DisplayName("harness tail exclusion falls back to the preceding tool_result block")
        void harnessTailFallbackMarksToolResultAndSkipsTail() {
            List<MessageParam> result =
                    formatter.format(
                            harnessConversationMessages(),
                            GenerateOptions.builder().cacheControl(true).build());

            assertEquals(5, result.size());
            assertFalse(lastBlockHasCacheControl(result.get(0)));
            assertFalse(lastBlockHasCacheControl(result.get(1)));
            assertFalse(lastBlockHasCacheControl(result.get(2)));
            assertTrue(lastBlockHasCacheControl(result.get(3)));
            assertTrue(result.get(3).content().asContentBlockParams().get(0).isToolResult());
            assertFalse(lastBlockHasCacheControl(result.get(4)));
        }

        @Test
        @DisplayName("disabled cacheControl produces zero automatic markers")
        void disabledCacheControlProducesNoMarkers() {
            List<Msg> messages = harnessConversationMessages();
            for (GenerateOptions opts :
                    new GenerateOptions[] {
                        null, GenerateOptions.builder().cacheControl(false).build()
                    }) {
                List<MessageParam> result = formatter.format(messages, opts);
                assertEquals(5, result.size());
                for (MessageParam param : result) {
                    assertFalse(lastBlockHasCacheControl(param));
                }
            }
        }

        @Test
        @DisplayName("explicit CACHE_CONTROL=true works when global cacheControl is disabled")
        void explicitTrueWorksWhenGlobalDisabled() {
            formatter.cacheTtl("1h");
            Msg explicit = msgWithCache(MsgRole.USER, "Cache me", true);

            List<MessageParam> oneArg = formatter.format(List.of(explicit));
            assertTrue(lastBlockHasCacheControl(oneArg.get(0)));
            assertEquals(
                    "1h",
                    oneArg.get(0)
                            .content()
                            .asContentBlockParams()
                            .get(0)
                            .asText()
                            .cacheControl()
                            .get()
                            .ttl()
                            .get()
                            .asString());

            List<MessageParam> twoArg =
                    formatter.format(
                            List.of(explicit, userMsg("Tail")),
                            GenerateOptions.builder().cacheControl(false).build());
            assertTrue(lastBlockHasCacheControl(twoArg.get(0)));
            assertFalse(lastBlockHasCacheControl(twoArg.get(1)));
        }

        @Test
        @DisplayName("system message honors explicit CACHE_CONTROL=false and true metadata")
        void systemMessageHonorsExplicitMetadata() {
            Msg disabledSystem = msgWithCache(MsgRole.SYSTEM, "Volatile system", false);
            MessageCreateParams.Builder disabledBuilder = createBuilder();
            formatter.applySystemMessage(disabledBuilder, List.of(disabledSystem), true);
            MessageCreateParams disabledParams = disabledBuilder.build();
            assertTrue(disabledParams.system().get().isString());

            formatter.cacheTtl("1h");
            Msg enabledSystem = msgWithCache(MsgRole.SYSTEM, "Pinned system", true);
            MessageCreateParams.Builder enabledBuilder = createBuilder();
            formatter.applySystemMessage(enabledBuilder, List.of(enabledSystem), false);
            MessageCreateParams enabledParams = enabledBuilder.build();
            assertTrue(enabledParams.system().get().isTextBlockParams());
            assertEquals(
                    "1h",
                    enabledParams
                            .system()
                            .get()
                            .asTextBlockParams()
                            .get(0)
                            .cacheControl()
                            .get()
                            .ttl()
                            .get()
                            .asString());
        }

        @Test
        @DisplayName("split system prefix honors explicit directives and revocable budget")
        void splitSystemPrefixHonorsExplicitDirectivesAndBudget() {
            Msg splitDisabled =
                    Msg.builder()
                            .role(MsgRole.SYSTEM)
                            .content(
                                    List.of(
                                            TextBlock.builder().text("Stable").build(),
                                            TextBlock.builder().text("Volatile").build()))
                            .metadata(
                                    Map.of(
                                            MessageMetadataKeys.SYSTEM_CACHE_PREFIX_BLOCKS,
                                            1,
                                            MessageMetadataKeys.CACHE_CONTROL,
                                            false))
                            .build();
            MessageCreateParams.Builder disabledBuilder = createBuilder();
            formatter.applySystemMessage(disabledBuilder, List.of(splitDisabled), true);
            assertTrue(disabledBuilder.build().system().orElseThrow().isString());

            Msg splitPinned =
                    splitDisabled.withMetadata(
                            Map.of(
                                    MessageMetadataKeys.SYSTEM_CACHE_PREFIX_BLOCKS,
                                    1,
                                    MessageMetadataKeys.CACHE_CONTROL,
                                    true));
            MessageCreateParams.Builder pinnedBuilder = createBuilder();
            formatter.applySystemMessage(pinnedBuilder, List.of(splitPinned), false);
            List<TextBlockParam> pinnedBlocks =
                    pinnedBuilder.build().system().orElseThrow().asTextBlockParams();
            assertEquals(2, pinnedBlocks.size());
            assertTrue(pinnedBlocks.get(0).cacheControl().isPresent());
            assertFalse(pinnedBlocks.get(1).cacheControl().isPresent());

            Msg splitAuto =
                    splitDisabled.withMetadata(
                            Map.of(MessageMetadataKeys.SYSTEM_CACHE_PREFIX_BLOCKS, 1));
            MessageCreateParams.Builder autoBuilder = createBuilder();
            formatter.applySystemMessage(autoBuilder, List.of(splitAuto), true);
            List<MessageParam> fourExplicitMessages =
                    formatter.format(
                            List.of(
                                    msgWithCache(MsgRole.USER, "1", true),
                                    msgWithCache(MsgRole.ASSISTANT, "2", true),
                                    msgWithCache(MsgRole.USER, "3", true),
                                    msgWithCache(MsgRole.ASSISTANT, "4", true)));
            MessageCreateParams budgeted =
                    AnthropicToolsHelper.applyCacheControlBudget(
                            autoBuilder.build(), fourExplicitMessages, formatter);
            List<TextBlockParam> budgetedBlocks =
                    budgeted.system().orElseThrow().asTextBlockParams();
            assertEquals(2, budgetedBlocks.size());
            assertFalse(budgetedBlocks.get(0).cacheControl().isPresent());
            assertFalse(budgetedBlocks.get(1).cacheControl().isPresent());
        }

        @Test
        @DisplayName("explicit true on durable tail stops backward scan before earlier messages")
        void explicitTrueStopsBackwardScan() {
            List<Msg> messages =
                    List.of(
                            userMsg("Earlier"),
                            msgWithCache(MsgRole.USER, "Durable tail", true),
                            msgWithCache(MsgRole.USER, "Session state", false));

            List<MessageParam> result =
                    formatter.format(
                            messages, GenerateOptions.builder().cacheControl(true).build());

            assertFalse(lastBlockHasCacheControl(result.get(0)));
            assertTrue(lastBlockHasCacheControl(result.get(1)));
            assertFalse(lastBlockHasCacheControl(result.get(2)));
        }

        @Test
        @DisplayName("merged consecutive tool messages honor the last explicit Boolean directive")
        void mergedToolMessagesUseLastExplicitDirective() {
            Msg tool1True =
                    Msg.builder()
                            .role(MsgRole.TOOL)
                            .content(
                                    ToolResultBlock.of(
                                            "c1", "t1", TextBlock.builder().text("r1").build()))
                            .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true))
                            .build();
            Msg tool2Null =
                    Msg.builder()
                            .role(MsgRole.TOOL)
                            .content(
                                    ToolResultBlock.of(
                                            "c2", "t2", TextBlock.builder().text("r2").build()))
                            .build();
            Msg tool3False =
                    Msg.builder()
                            .role(MsgRole.TOOL)
                            .content(
                                    ToolResultBlock.of(
                                            "c3", "t3", TextBlock.builder().text("r3").build()))
                            .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, false))
                            .build();

            // [true, null] -> true wins even without global cacheControl
            List<MessageParam> keepTrue = formatter.format(List.of(tool1True, tool2Null), null);
            assertEquals(1, keepTrue.size());
            assertTrue(lastBlockHasCacheControl(keepTrue.get(0)));

            // [true, false] -> false overrides prior true and blocks automatic marker
            List<MessageParam> overriddenFalse =
                    formatter.format(
                            List.of(tool1True, tool3False),
                            GenerateOptions.builder().cacheControl(true).build());
            assertEquals(1, overriddenFalse.size());
            assertFalse(lastBlockHasCacheControl(overriddenFalse.get(0)));
        }

        @Test
        @DisplayName("multi-agent formatter skips tail exclusion and honors merged directives")
        void multiAgentFormatterRespectsTailExclusionAndMergedDirectives() {
            AnthropicMultiAgentFormatter multiFormatter = new AnthropicMultiAgentFormatter();
            List<MessageParam> result =
                    multiFormatter.format(
                            harnessConversationMessages(),
                            GenerateOptions.builder().cacheControl(true).build());

            // [0]=merged(skills, turn1), [1]=assistant(tool_use), [2]=user(tool_result),
            // [3]=merged(session-state, CACHE_CONTROL=false)
            assertEquals(4, result.size());
            assertFalse(lastBlockHasCacheControl(result.get(0)));
            assertFalse(lastBlockHasCacheControl(result.get(1)));
            assertTrue(lastBlockHasCacheControl(result.get(2)));
            assertFalse(lastBlockHasCacheControl(result.get(3)));

            List<MessageParam> suppressedMerge =
                    multiFormatter.format(
                            List.of(
                                    msgWithCache(MsgRole.USER, "Keep", true),
                                    msgWithCache(MsgRole.ASSISTANT, "Exclude", false)),
                            GenerateOptions.builder().cacheControl(true).build());
            assertEquals(1, suppressedMerge.size());
            assertFalse(lastBlockHasCacheControl(suppressedMerge.get(0)));
        }

        @Test
        void preservesCacheBoundaryWithoutAToolSequence() {
            var multi = new AnthropicMultiAgentFormatter();
            Msg durable = msgWithCache(MsgRole.USER, "Keep", true);
            Msg tail =
                    userMsg("Tail")
                            .withMetadata(
                                    Map.of(
                                            MessageMetadataKeys.CACHE_CONTROL, false,
                                            PromptCacheMetadata.CACHE_CONTROL_PROJECTION, true));
            for (boolean automatic : new boolean[] {false, true}) {
                GenerateOptions options = GenerateOptions.builder().cacheControl(automatic).build();
                List<MessageParam> result = multi.format(List.of(durable, tail), options);
                assertEquals(2, result.size());
                assertTrue(lastBlockHasCacheControl(result.get(0)));
                assertFalse(lastBlockHasCacheControl(result.get(1)));
                assertEquals(
                        result.get(0),
                        multi.format(
                                        List.of(
                                                durable,
                                                tail.withContent(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text("Updated tail")
                                                                        .build()))),
                                        options)
                                .get(0));
            }
            assertEquals(1, multi.format(List.of(userMsg("Keep"), tail)).size());
        }

        @Test
        void thinkingWithEmptyTextSkipsAutomaticPlacementButHonorsExplicitTrue() {
            Msg thinking =
                    Msg.builder()
                            .role(MsgRole.ASSISTANT)
                            .content(
                                    ThinkingBlock.builder().thinking("reasoning").build(),
                                    TextBlock.builder().text("").build())
                            .build();
            Msg tail = msgWithCache(MsgRole.USER, "Tail", false);
            GenerateOptions options = GenerateOptions.builder().cacheControl(true).build();
            List<MessageParam> automatic =
                    formatter.format(List.of(userMsg("Keep"), thinking, tail), options);
            assertTrue(lastBlockHasCacheControl(automatic.get(0)));
            assertFalse(
                    automatic
                            .get(1)
                            .content()
                            .asContentBlockParams()
                            .get(0)
                            .cacheControl()
                            .isPresent());

            Msg marked = thinking.withMetadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true));
            List<MessageParam> explicit =
                    formatter.format(List.of(userMsg("Keep"), marked, tail), options);
            assertFalse(lastBlockHasCacheControl(explicit.get(0)));
            var reasoning = explicit.get(1).content().asContentBlockParams().get(0).asText();
            assertEquals("reasoning", reasoning.text());
            assertTrue(reasoning.cacheControl().isPresent());
            assertTrue(
                    new AnthropicMultiAgentFormatter()
                            .format(List.of(thinking), options).stream()
                                    .noneMatch(
                                            AnthropicCacheControlTest::lastBlockHasCacheControl));
        }

        @Test
        void removingAutomaticSystemMarkerPreservesOtherSystemBlocks() {
            var request = createBuilder();
            formatter.applySystemMessage(
                    request, List.of(msgWithCache(MsgRole.SYSTEM, "Framework text", null)), true);
            TextBlockParam automatic =
                    request.build().system().orElseThrow().asTextBlockParams().get(0);
            TextBlockParam explicit =
                    TextBlockParam.builder()
                            .text("Caller text")
                            .cacheControl(CacheControlEphemeral.builder().build())
                            .build();
            var prefix = request.systemOfTextBlockParams(List.of(automatic, explicit)).build();
            List<MessageParam> messages =
                    formatter.format(
                            List.of(
                                    msgWithCache(MsgRole.USER, "1", true),
                                    msgWithCache(MsgRole.USER, "2", true),
                                    msgWithCache(MsgRole.USER, "3", true)));

            var result = AnthropicToolsHelper.applyCacheControlBudget(prefix, messages, formatter);
            var blocks = result.system().orElseThrow().asTextBlockParams();
            assertEquals(2, blocks.size());
            assertEquals("Framework text", blocks.get(0).text());
            assertTrue(blocks.get(0).cacheControl().isEmpty());
            assertEquals(explicit, blocks.get(1));
        }

        @Test
        void directScopedFormatRetainsInheritedPolicyAndLegacyDoFormat() {
            var extended =
                    new AnthropicChatFormatter() {
                        @Override
                        public ChatResponse parseResponse(Object response, Instant startTime) {
                            return super.parseResponse(response, startTime);
                        }
                    };
            GenerateOptions options = GenerateOptions.builder().cacheControl(true).build();
            assertTrue(
                    lastBlockHasCacheControl(
                            extended.format(List.of(userMsg("Keep")), options).get(0)));

            var legacy =
                    new AnthropicChatFormatter() {
                        @Override
                        public List<MessageParam> doFormat(List<Msg> msgs) {
                            return List.of(MessageParam.ofUser("Legacy doFormat"));
                        }
                    };
            assertEquals(
                    "Legacy doFormat",
                    legacy.format(List.of(userMsg("Keep")), options).get(0).content().asString());

            var multi =
                    new AnthropicMultiAgentFormatter() {
                        @Override
                        public ChatResponse parseResponse(Object response, Instant startTime) {
                            return super.parseResponse(response, startTime);
                        }
                    };
            assertTrue(
                    lastBlockHasCacheControl(
                            multi.format(List.of(userMsg("Keep")), options).get(0)));
        }

        @Test
        void ineligibleExplicitMarkerDoesNotStopFallback() {
            Msg serverToolUse =
                    Msg.builder()
                            .role(MsgRole.ASSISTANT)
                            .content(
                                    ToolUseBlock.builder()
                                            .id("srvtoolu_1")
                                            .name("web_search")
                                            .metadata(
                                                    Map.of(ToolUseBlock.METADATA_SERVER_TOOL, true))
                                            .build())
                            .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true))
                            .build();
            List<MessageParam> result =
                    formatter.format(
                            List.of(
                                    userMsg("Keep"),
                                    serverToolUse,
                                    msgWithCache(MsgRole.USER, "Tail", false)),
                            GenerateOptions.builder().cacheControl(true).build());
            assertTrue(lastBlockHasCacheControl(result.get(0)));
            assertTrue(result.get(1).content().asContentBlockParams().get(0).isServerToolUse());
            assertFalse(lastBlockHasCacheControl(result.get(2)));
        }

        @Test
        void splitAssistantToolResultConsumesItsExplicitDirectiveOnce() {
            Msg mixed =
                    Msg.builder()
                            .role(MsgRole.ASSISTANT)
                            .content(
                                    List.of(
                                            TextBlock.builder().text("Done").build(),
                                            ToolResultBlock.of(
                                                    "c1",
                                                    "t1",
                                                    TextBlock.builder().text("r1").build())))
                            .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true))
                            .build();
            List<MessageParam> result = formatter.format(List.of(mixed));
            assertEquals(2, result.size());
            assertFalse(lastBlockHasCacheControl(result.get(0)));
            assertTrue(lastBlockHasCacheControl(result.get(1)));
        }

        @Test
        @DisplayName("backward scan skips pure thinking-only message and marks preceding message")
        void backwardScanSkipsThinkingOnlyMessage() {
            MessageParam user = MessageParam.ofUser("Preceding user");
            MessageParam thinkingOnly =
                    MessageParam.ofAssistantOfContentBlockParams(
                            List.of(
                                    ContentBlockParam.ofThinking(
                                            ThinkingBlockParam.builder()
                                                    .thinking("reasoning")
                                                    .signature("sig")
                                                    .build())));
            MessageParam tailExcluded = MessageParam.ofUser("Session state");

            List<Boolean> directives = new ArrayList<>();
            directives.add(null);
            directives.add(null);
            directives.add(Boolean.FALSE);

            List<MessageParam> result =
                    formatter.applyAutomaticCacheControl(
                            List.of(user, thinkingOnly, tailExcluded),
                            directives,
                            GenerateOptions.builder().cacheControl(true).build(),
                            0);

            assertTrue(lastBlockHasCacheControl(result.get(0)));
            assertTrue(result.get(1).content().asContentBlockParams().get(0).isThinking());
            assertFalse(lastBlockHasCacheControl(result.get(2)));
        }

        @Test
        @DisplayName("automatic strategy never exceeds Anthropic four-breakpoint limit")
        void fourBreakpointGuardrail() {
            List<Msg> messages =
                    List.of(
                            msgWithCache(MsgRole.USER, "Explicit 1", true),
                            msgWithCache(MsgRole.ASSISTANT, "Explicit 2", true),
                            userMsg("Auto tail"));

            // reserved=2 (tools + system) + 2 explicit = 4 -> auto tail must stay unmarked
            List<MessageParam> capped =
                    formatter.format(
                            messages, GenerateOptions.builder().cacheControl(true).build(), 2);
            assertTrue(lastBlockHasCacheControl(capped.get(0)));
            assertTrue(lastBlockHasCacheControl(capped.get(1)));
            assertFalse(lastBlockHasCacheControl(capped.get(2)));

            // reserved=1 + 2 explicit = 3 -> auto tail gets the 4th slot
            List<MessageParam> roomForOneMore =
                    formatter.format(
                            messages, GenerateOptions.builder().cacheControl(true).build(), 1);
            assertTrue(lastBlockHasCacheControl(roomForOneMore.get(0)));
            assertTrue(lastBlockHasCacheControl(roomForOneMore.get(1)));
            assertTrue(lastBlockHasCacheControl(roomForOneMore.get(2)));
        }
    }
}
