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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
                                                    .metadata(
                                                            AnthropicThinkingMetadata.thinking(
                                                                    blockIndex,
                                                                    thinking.thinking(),
                                                                    thinking.signature()))
                                                    .build()));

            // Redacted thinking block
            block.redactedThinking()
                    .ifPresent(
                            redactedThinking ->
                                    contentBlocks.add(
                                            ThinkingBlock.builder()
                                                    .metadata(
                                                            AnthropicThinkingMetadata
                                                                    .redactedThinking(
                                                                            blockIndex,
                                                                            redactedThinking
                                                                                    .data()))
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
        long cacheCreate = message.usage().cacheCreationInputTokens().orElse(0L);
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
     * Parse streaming Anthropic events to ChatResponse Flux.
     */
    public static Flux<ChatResponse> parseStreamEvents(
            Flux<RawMessageStreamEvent> eventFlux, Instant startTime) {
        return Flux.defer(
                () -> {
                    StreamState streamState = new StreamState();
                    return eventFlux
                            .flatMap(
                                    event -> {
                                        try {
                                            return Flux.just(
                                                    parseStreamEvent(
                                                            event, startTime, streamState));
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
    private static ChatResponse parseStreamEvent(RawMessageStreamEvent event, Instant startTime) {
        return parseStreamEvent(event, startTime, new StreamState());
    }

    private static ChatResponse parseStreamEvent(
            RawMessageStreamEvent event, Instant startTime, StreamState streamState) {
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
            long cacheReadTokens = startUsage.cacheReadInputTokens().orElse(0L);
            long cacheCreationTokens = startUsage.cacheCreationInputTokens().orElse(0L);
            // Anthropic reports input_tokens excluding cached tokens; add them back so
            // cachedTokens stays a subset of inputTokens (ChatUsage invariant).
            streamState.inputTokens =
                    (int) (startUsage.inputTokens() + cacheReadTokens + cacheCreationTokens);
            streamState.cachedTokens = (int) cacheReadTokens;
            streamState.cacheCreationTokens = (int) cacheCreationTokens;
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
                    .ifPresent(streamState.citations::add);

            deltaEvent
                    .delta()
                    .thinking()
                    .ifPresent(
                            thinkingDelta -> {
                                streamState.appendThinking(
                                        deltaEvent.index(), thinkingDelta.thinking());
                                contentBlocks.add(
                                        ThinkingBlock.builder()
                                                .thinking(thinkingDelta.thinking())
                                                .build());
                            });

            deltaEvent
                    .delta()
                    .signature()
                    .ifPresent(
                            signatureDelta ->
                                    streamState.appendSignature(
                                            deltaEvent.index(), signatureDelta.signature()));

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
                    .thinking()
                    .ifPresent(
                            thinking -> {
                                streamState.thinkingByIndex.remove(startEvent.index());
                                streamState.appendThinking(startEvent.index(), thinking.thinking());
                                streamState.appendSignature(
                                        startEvent.index(), thinking.signature());
                                if (!thinking.thinking().isEmpty()) {
                                    contentBlocks.add(
                                            ThinkingBlock.builder()
                                                    .thinking(thinking.thinking())
                                                    .build());
                                }
                            });

            startEvent
                    .contentBlock()
                    .redactedThinking()
                    .ifPresent(
                            redactedThinking ->
                                    contentBlocks.add(
                                            ThinkingBlock.builder()
                                                    .metadata(
                                                            AnthropicThinkingMetadata
                                                                    .redactedThinking(
                                                                            startEvent.index(),
                                                                            redactedThinking
                                                                                    .data()))
                                                    .build()));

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

        if (event.isContentBlockStop()) {
            long index = event.asContentBlockStop().index();
            ThinkingState thinking = streamState.thinkingByIndex.remove(index);
            if (thinking != null && thinking.signature.length() > 0) {
                contentBlocks.add(
                        ThinkingBlock.builder()
                                .metadata(
                                        AnthropicThinkingMetadata.thinking(
                                                index,
                                                thinking.text.toString(),
                                                thinking.signature.toString()))
                                .build());
            }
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
            long cacheReadTokens =
                    deltaUsage.cacheReadInputTokens().orElse((long) streamState.cachedTokens);
            long cacheCreationTokens =
                    deltaUsage
                            .cacheCreationInputTokens()
                            .orElse((long) streamState.cacheCreationTokens);
            long inputTokens =
                    deltaUsage.inputTokens().isPresent()
                            ? deltaUsage.inputTokens().get() + cacheReadTokens + cacheCreationTokens
                            : streamState.inputTokens;
            long reasoningTokens =
                    deltaUsage
                            .outputTokensDetails()
                            .map(details -> details.thinkingTokens())
                            .orElse(0L);
            usage =
                    ChatUsage.builder()
                            .inputTokens((int) inputTokens)
                            .cachedTokens((int) cacheReadTokens)
                            .cacheCreationTokens((int) cacheCreationTokens)
                            .outputTokens((int) deltaUsage.outputTokens())
                            .reasoningTokens((int) reasoningTokens)
                            .time(Duration.between(startTime, Instant.now()).toMillis() / 1000.0)
                            .build();
            if (!streamState.citations.isEmpty()) {
                metadata =
                        Map.of(
                                AnthropicCitationConverter.MD_CITATIONS,
                                List.copyOf(streamState.citations));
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

    private static final class StreamState {

        // Flux.defer creates one state per subscriber; upstream signals are serialized.
        private final Map<Long, ThinkingState> thinkingByIndex = new HashMap<>();
        private final List<Map<String, Object>> citations = new ArrayList<>();
        private int inputTokens;
        private int cachedTokens;
        private int cacheCreationTokens;

        private void appendThinking(long index, String thinking) {
            if (thinking != null && !thinking.isEmpty()) {
                thinkingByIndex
                        .computeIfAbsent(index, ignored -> new ThinkingState())
                        .text
                        .append(thinking);
            }
        }

        private void appendSignature(long index, String signature) {
            if (signature != null && !signature.isEmpty()) {
                thinkingByIndex
                        .computeIfAbsent(index, ignored -> new ThinkingState())
                        .signature
                        .append(signature);
            }
        }
    }

    private static final class ThinkingState {
        private final StringBuilder text = new StringBuilder();
        private final StringBuilder signature = new StringBuilder();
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
}
