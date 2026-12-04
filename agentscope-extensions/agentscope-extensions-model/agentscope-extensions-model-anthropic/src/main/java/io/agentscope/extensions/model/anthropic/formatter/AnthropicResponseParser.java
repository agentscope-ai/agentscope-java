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

import com.anthropic.core.JsonValue;
import com.anthropic.core.ObjectMappers;
import com.anthropic.models.messages.CacheCreation;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.RawMessageStreamEvent;
import com.anthropic.models.messages.StopReason;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolCallState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.tool.ToolValidator;
import io.agentscope.core.util.JsonUtils;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;

/**
 * Parses Anthropic API responses (both streaming and non-streaming) into AgentScope ChatResponse
 * objects.
 */
public class AnthropicResponseParser {

    private static final Logger log = LoggerFactory.getLogger(AnthropicResponseParser.class);
    private static final AnthropicServerToolHelper SERVER_TOOL_HELPER =
            AnthropicServerToolHelper.instance();

    /**
     * Parse non-streaming Anthropic Message to ChatResponse.
     */
    public static ChatResponse parseMessage(Message message, Instant startTime) {
        List<ContentBlock> contentBlocks = new ArrayList<>();
        List<Map<String, Object>> citations = new ArrayList<>();

        // Process content blocks
        for (int index = 0; index < message.content().size(); index++) {
            long blockIndex = index;
            var block = message.content().get(index);
            // Text block
            block.text()
                    .ifPresent(
                            textBlock -> {
                                textBlock
                                        .citations()
                                        .ifPresent(
                                                providerCitations ->
                                                        citations.addAll(
                                                                AnthropicCitationConverter.convert(
                                                                        providerCitations,
                                                                        blockIndex)));
                                contentBlocks.add(
                                        TextBlock.builder().text(textBlock.text()).build());
                            });

            // Tool use block
            block.toolUse()
                    .ifPresent(
                            toolUse -> {
                                if (!ToolValidator.requireNonBlank(
                                        "Anthropic", toolUse.name(), toolUse.id())) {
                                    return;
                                }
                                Map<String, Object> input =
                                        parseJsonInput(toolUse._input(), toolUse.name());
                                contentBlocks.add(
                                        ToolUseBlock.builder()
                                                .id(toolUse.id())
                                                .name(toolUse.name())
                                                .input(input)
                                                .content(JsonUtils.getJsonCodec().toJson(input))
                                                .build());
                            });

            // Thinking block (extended thinking)
            block.thinking()
                    .ifPresent(
                            thinking ->
                                    contentBlocks.add(
                                            ThinkingBlock.builder()
                                                    .thinking(thinking.thinking())
                                                    .build()));

            // Server tool use block (e.g. web_search executed on Anthropic's side)
            block.serverToolUse()
                    .ifPresent(
                            serverToolUse -> {
                                ToolUseBlock decoded = SERVER_TOOL_HELPER.decodeUse(serverToolUse);
                                if (decoded != null) {
                                    contentBlocks.add(decoded);
                                }
                            });

            // Server tool result blocks (results of tools executed on Anthropic's side)
            SERVER_TOOL_HELPER
                    .toResultParam(block)
                    .ifPresent(param -> contentBlocks.add(SERVER_TOOL_HELPER.decodeResult(param)));
        }

        // Parse usage
        long baseInput = message.usage().inputTokens();
        long cacheRead = message.usage().cacheReadInputTokens().orElse(0L);
        long cacheCreate5m = extractCacheCreation5m(message.usage().cacheCreation());
        long cacheCreate1h = extractCacheCreation1h(message.usage().cacheCreation());
        long cacheCreate =
                message.usage().cacheCreationInputTokens().orElse(cacheCreate5m + cacheCreate1h);
        long reasoning =
                message.usage()
                        .outputTokensDetails()
                        .map(details -> details.thinkingTokens())
                        .orElse(0L);
        ChatUsage usage =
                ChatUsage.builder()
                        .inputTokens((int) (baseInput + cacheRead + cacheCreate))
                        .outputTokens((int) message.usage().outputTokens())
                        .cachedTokens((int) cacheRead)
                        .cacheCreationTokens((int) cacheCreate)
                        .cacheCreation5mTokens((int) cacheCreate5m)
                        .cacheCreation1hTokens((int) cacheCreate1h)
                        .reasoningTokens((int) reasoning)
                        .time(Duration.between(startTime, Instant.now()).toMillis() / 1000.0)
                        .build();

        ChatResponse.Builder response =
                ChatResponse.builder()
                        .id(resolveMessageId(message))
                        .content(contentBlocks)
                        .usage(usage)
                        .finishReason(message.stopReason().map(StopReason::asString).orElse(null));
        if (!citations.isEmpty()) {
            response.metadata(
                    Map.of(AnthropicCitationConverter.MD_CITATIONS, List.copyOf(citations)));
        }
        return response.build();
    }

    /**
     * Mutable holder for prompt token counts observed on the message_start event, so the final
     * usage emitted on message_delta can include input and cached token counts.
     */
    private static class StreamUsageState {
        long baseInputTokens;
        long cachedTokens;
        long cacheCreationTokens;
        long cacheCreation5mTokens;
        long cacheCreation1hTokens;
        final List<Map<String, Object>> citations = new ArrayList<>();
    }

    /**
     * Parse streaming Anthropic events to ChatResponse Flux.
     */
    public static Flux<ChatResponse> parseStreamEvents(
            Flux<RawMessageStreamEvent> eventFlux, Instant startTime) {
        return Flux.defer(
                () -> {
                    StreamUsageState usageState = new StreamUsageState();
                    return eventFlux
                            .flatMap(
                                    event -> {
                                        try {
                                            return Flux.just(
                                                    parseStreamEvent(event, startTime, usageState));
                                        } catch (Exception e) {
                                            log.warn(
                                                    "Error parsing stream event: {}",
                                                    e.getMessage());
                                            return Flux.empty();
                                        }
                                    })
                            .filter(
                                    response ->
                                            response != null
                                                    && (!response.getContent().isEmpty()
                                                            || response.getUsage() != null));
                });
    }

    /**
     * Parse single stream event.
     */
    private static ChatResponse parseStreamEvent(
            RawMessageStreamEvent event, Instant startTime, StreamUsageState usageState) {
        List<ContentBlock> contentBlocks = new ArrayList<>();
        ChatUsage usage = null;
        String messageId = null;
        String finishReason = null;
        Map<String, Object> metadata = null;

        // Message start - record prompt usage (input tokens and cache read/creation tokens) so
        // the final usage emitted on message_delta can include it
        if (event.isMessageStart()) {
            var startMessage = event.asMessageStart().message();
            messageId = resolveMessageId(startMessage);

            var startUsage = startMessage.usage();
            usageState.baseInputTokens = startUsage.inputTokens();
            usageState.cachedTokens = startUsage.cacheReadInputTokens().orElse(0L);
            usageState.cacheCreation5mTokens = extractCacheCreation5m(startUsage.cacheCreation());
            usageState.cacheCreation1hTokens = extractCacheCreation1h(startUsage.cacheCreation());
            usageState.cacheCreationTokens =
                    startUsage
                            .cacheCreationInputTokens()
                            .orElse(
                                    usageState.cacheCreation5mTokens
                                            + usageState.cacheCreation1hTokens);
        }

        // Content block delta - text
        if (event.isContentBlockDelta()) {
            var deltaEvent = event.asContentBlockDelta();

            deltaEvent
                    .delta()
                    .text()
                    .ifPresent(
                            textDelta ->
                                    contentBlocks.add(
                                            TextBlock.builder().text(textDelta.text()).build()));

            deltaEvent
                    .delta()
                    .citations()
                    .flatMap(
                            citationsDelta ->
                                    AnthropicCitationConverter.convert(
                                            citationsDelta.citation(), deltaEvent.index()))
                    .ifPresent(usageState.citations::add);

            deltaEvent
                    .delta()
                    .thinking()
                    .ifPresent(
                            thinkingDelta ->
                                    contentBlocks.add(
                                            ThinkingBlock.builder()
                                                    .thinking(thinkingDelta.thinking())
                                                    .build()));

            // Input JSON delta (tool calling)
            deltaEvent
                    .delta()
                    .inputJson()
                    .ifPresent(
                            jsonDelta -> {
                                // Create fragment ToolUseBlock for accumulation
                                contentBlocks.add(
                                        ToolUseBlock.builder()
                                                .id("") // Empty ID indicates fragment
                                                .name("__fragment__") // Fragment marker
                                                .content(jsonDelta.partialJson())
                                                .input(Map.of())
                                                .build());
                            });
        }

        // Content block start - tool use
        if (event.isContentBlockStart()) {
            var startEvent = event.asContentBlockStart();

            startEvent
                    .contentBlock()
                    .toolUse()
                    .ifPresent(
                            toolUse -> {
                                if (!ToolValidator.requireNonBlank(
                                        "Anthropic", toolUse.name(), toolUse.id())) {
                                    return;
                                }
                                contentBlocks.add(
                                        ToolUseBlock.builder()
                                                .id(toolUse.id())
                                                .name(toolUse.name())
                                                .input(Map.of())
                                                .content("")
                                                .build());
                            });

            // Server tool use start (input arrives via subsequent input_json_delta events
            // which are accumulated through the regular fragment mechanism)
            startEvent
                    .contentBlock()
                    .serverToolUse()
                    .ifPresent(
                            serverToolUse -> {
                                if (!ToolValidator.requireNonBlank(
                                        "Anthropic",
                                        serverToolUse.name().asString(),
                                        serverToolUse.id())) {
                                    return;
                                }
                                contentBlocks.add(
                                        ToolUseBlock.builder()
                                                .id(serverToolUse.id())
                                                .name(serverToolUse.name().asString())
                                                .input(Map.of())
                                                .content("")
                                                .metadata(
                                                        Map.of(
                                                                ToolUseBlock.METADATA_SERVER_TOOL,
                                                                true))
                                                .state(ToolCallState.FINISHED)
                                                .build());
                            });

            // Server tool results arrive complete in the start event
            SERVER_TOOL_HELPER
                    .toResultParam(startEvent.contentBlock())
                    .ifPresent(param -> contentBlocks.add(SERVER_TOOL_HELPER.decodeResult(param)));
        }

        // Message delta - final usage information; combine the cumulative output tokens with
        // the prompt usage captured on message_start
        if (event.isMessageDelta()) {
            finishReason =
                    event.asMessageDelta()
                            .delta()
                            .stopReason()
                            .map(StopReason::asString)
                            .orElse(null);
            var deltaUsage = event.asMessageDelta().usage();
            usageState.baseInputTokens =
                    deltaUsage.inputTokens().orElse(usageState.baseInputTokens);
            usageState.cachedTokens =
                    deltaUsage.cacheReadInputTokens().orElse(usageState.cachedTokens);
            Optional<Long> reportedCreation = deltaUsage.cacheCreationInputTokens();
            Map<?, ?> creationDetails =
                    deltaCacheCreationDetails(deltaUsage._additionalProperties());
            if (creationDetails != null) {
                // 分档对象是本次用量快照，缺失的档位不能继承上一条事件的值。
                usageState.cacheCreation5mTokens =
                        readCacheCreationTokens(creationDetails.get("ephemeral_5m_input_tokens"));
                usageState.cacheCreation1hTokens =
                        readCacheCreationTokens(creationDetails.get("ephemeral_1h_input_tokens"));
                usageState.cacheCreationTokens =
                        reportedCreation.orElse(
                                usageState.cacheCreation5mTokens
                                        + usageState.cacheCreation1hTokens);
            } else if (reportedCreation.isPresent()
                    && reportedCreation.get() != usageState.cacheCreationTokens) {
                usageState.cacheCreationTokens = reportedCreation.get();
                usageState.cacheCreation5mTokens = 0;
                usageState.cacheCreation1hTokens = 0;
            }
            long inputTokens =
                    usageState.baseInputTokens
                            + usageState.cachedTokens
                            + usageState.cacheCreationTokens;
            long reasoningTokens =
                    deltaUsage
                            .outputTokensDetails()
                            .map(details -> details.thinkingTokens())
                            .orElse(0L);
            usage =
                    ChatUsage.builder()
                            .inputTokens((int) inputTokens)
                            .cachedTokens((int) usageState.cachedTokens)
                            .cacheCreationTokens((int) usageState.cacheCreationTokens)
                            .cacheCreation5mTokens((int) usageState.cacheCreation5mTokens)
                            .cacheCreation1hTokens((int) usageState.cacheCreation1hTokens)
                            .outputTokens((int) deltaUsage.outputTokens())
                            .reasoningTokens((int) reasoningTokens)
                            .time(Duration.between(startTime, Instant.now()).toMillis() / 1000.0)
                            .build();
            if (!usageState.citations.isEmpty()) {
                metadata =
                        Map.of(
                                AnthropicCitationConverter.MD_CITATIONS,
                                List.copyOf(usageState.citations));
            }
        }

        return ChatResponse.builder()
                .id(messageId)
                .content(contentBlocks)
                .usage(usage)
                .metadata(metadata)
                .finishReason(finishReason)
                .build();
    }

    /**
     * Resolves the Anthropic message id without failing when a proxy strips the field.
     *
     * <p>The SDK's typed {@code id()} accessor throws {@code AnthropicInvalidDataException} when
     * the field is absent, so prefer the raw {@code _id()} field and fall back to the typed
     * accessor when the raw field is unavailable. Returning {@code null} is safe: {@code
     * ChatResponse.Builder} generates an id when none is set.
     */
    private static String resolveMessageId(Message message) {
        if (message == null) {
            return null;
        }

        var rawId = message._id();
        if (rawId != null && !rawId.isMissing()) {
            return rawId.asString().orElse(null);
        }

        try {
            return message.id();
        } catch (Exception e) {
            log.debug("Anthropic response has no message id, using a generated one");
            return null;
        }
    }

    /**
     * Parse JsonValue to Map for tool input.
     */
    static Map<String, Object> parseJsonInput(JsonValue jsonValue, String toolName) {
        if (jsonValue == null) {
            return Map.of();
        }

        try {
            String jsonString = ObjectMappers.jsonMapper().writeValueAsString(jsonValue);
            @SuppressWarnings("unchecked")
            Map<String, Object> result = JsonUtils.getJsonCodec().fromJson(jsonString, Map.class);
            return result != null ? result : Map.of();
        } catch (Exception e) {
            log.warn("Failed to parse tool input JSON for tool {}: {}", toolName, e.getMessage());
            return Map.of();
        }
    }

    private static long extractCacheCreation5m(Optional<CacheCreation> cacheCreationOpt) {
        if (cacheCreationOpt == null || cacheCreationOpt.isEmpty()) {
            return 0L;
        }
        CacheCreation cc = cacheCreationOpt.get();
        var field = cc._ephemeral5mInputTokens();
        return field != null ? field.asKnown().orElse(0L) : cc.ephemeral5mInputTokens();
    }

    private static long extractCacheCreation1h(Optional<CacheCreation> cacheCreationOpt) {
        if (cacheCreationOpt == null || cacheCreationOpt.isEmpty()) {
            return 0L;
        }
        CacheCreation cc = cacheCreationOpt.get();
        var field = cc._ephemeral1hInputTokens();
        return field != null ? field.asKnown().orElse(0L) : cc.ephemeral1hInputTokens();
    }

    private static Map<?, ?> deltaCacheCreationDetails(Map<String, JsonValue> additional) {
        JsonValue raw = additional == null ? null : additional.get("cache_creation");
        if (raw == null || raw.isMissing() || raw.isNull()) {
            return null;
        }
        Optional<?> value = raw.asObject();
        return value != null && value.orElse(null) instanceof Map<?, ?> details ? details : null;
    }

    private static long readCacheCreationTokens(Object val) {
        if (val instanceof JsonValue raw) {
            Optional<?> number = raw.asNumber();
            val = number != null ? number.orElse(null) : null;
        }
        return val instanceof Number number ? number.longValue() : 0;
    }
}
