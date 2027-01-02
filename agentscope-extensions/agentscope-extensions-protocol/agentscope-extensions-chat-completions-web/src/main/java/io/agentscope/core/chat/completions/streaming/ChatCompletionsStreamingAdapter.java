/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * You may not use this file except in compliance with the License.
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
package io.agentscope.core.chat.completions.streaming;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Event;
import io.agentscope.core.agent.EventSource;
import io.agentscope.core.agent.EventType;
import io.agentscope.core.agent.StreamOptions;
import io.agentscope.core.chat.completions.builder.ChatCompletionsResponseBuilder;
import io.agentscope.core.chat.completions.model.ChatCompletionsChunk;
import io.agentscope.core.chat.completions.model.ToolCall;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.MiddlewareBase.ExtensionPoint;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import reactor.core.publisher.Flux;

/**
 * Framework-agnostic adapter for handling streaming chat completion responses.
 *
 * <p>This adapter converts agent events to OpenAI-compatible {@link ChatCompletionsChunk} objects.
 * It is designed to be used by framework-specific adapters (e.g., Spring SSE, Quarkus Multi) that
 * handle the final serialization and transport.
 *
 * <p><b>Design Philosophy:</b>
 *
 * <ul>
 *   <li>Core streaming logic is framework-agnostic
 *   <li>Returns {@link Flux} of {@link ChatCompletionsChunk} (not framework-specific types)
 *   <li>Framework adapters (in starter modules) handle SSE/transport specifics
 * </ul>
 *
 * <p><b>Supported Event Types:</b>
 *
 * <ul>
 *   <li>{@link EventType#REASONING} - Text content and tool call decisions
 *   <li>{@link EventType#TOOL_RESULT} - Tool execution results
 *   <li>{@link EventType#AGENT_RESULT} - Final iteration-limit summary and terminal finish reason
 * </ul>
 *
 * <p><b>Output Chunk Types:</b>
 *
 * <ul>
 *   <li>Text chunks - Incremental text content
 *   <li>Tool call chunks - When agent decides to call tools
 *   <li>Finish chunks - Stream completion with finish_reason
 * </ul>
 */
public class ChatCompletionsStreamingAdapter {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    /** Constructs a new {@code ChatCompletionsStreamingAdapter}. */
    public ChatCompletionsStreamingAdapter() {}

    /**
     * Stream agent events as OpenAI-compatible chunks.
     *
     * <p>Subscribes to agent's event stream and converts each event to one or more {@link
     * ChatCompletionsChunk} objects following OpenAI's streaming format.
     *
     * <p><b>Text Deduplication:</b> In incremental mode, agents send text deltas (isLast=false)
     * followed by a final accumulated event (isLast=true). To avoid duplication, we filter text
     * from the last REASONING event if text deltas were seen. When middleware can rewrite the
     * reply, its authoritative text comes from AGENT_RESULT instead of the early reasoning hooks.
     *
     * @param agent The agent to stream from
     * @param messages The messages to send to the agent
     * @param requestId The request ID for tracking (used as chunk ID)
     * @param model The model name to include in chunks
     * @return A {@link Flux} of {@link ChatCompletionsChunk} objects
     */
    public Flux<ChatCompletionsChunk> stream(
            ReActAgent agent, List<Msg> messages, String requestId, String model) {
        StreamOptions options =
                StreamOptions.builder()
                        .eventTypes(
                                EventType.REASONING,
                                EventType.TOOL_RESULT,
                                EventType.SUMMARY,
                                EventType.AGENT_RESULT)
                        .includeSummaryChunk(false)
                        .incremental(true)
                        .build();

        return agent.stream(messages, options)
                .filter(event -> event.getMessage() != null)
                .transformDeferred(
                        events -> {
                            // Each child invocation tags all its events with the same source;
                            // null identifies the root. Track only unfinished reasoning turns.
                            Set<EventSource> incrementalSources = new HashSet<>();
                            StreamToolCalls toolCalls = new StreamToolCalls();
                            boolean deferDirect =
                                    !agent.middlewaresAt(ExtensionPoint.ON_FINAL_ANSWER).isEmpty()
                                            || !agent.middlewaresAt(ExtensionPoint.ON_AGENT)
                                                    .isEmpty();
                            boolean deferRootText =
                                    deferDirect
                                            || !agent.middlewaresAt(ExtensionPoint.ON_MODEL_CALL)
                                                    .isEmpty();
                            AtomicBoolean awaitingFinalSummary = new AtomicBoolean();
                            AtomicReference<Msg> streamedRootReply = new AtomicReference<>();
                            return events.concatMap(
                                    event -> {
                                        EventSource source = event.getSource();
                                        EventType type = event.getType();
                                        // A summary candidate can be replaced or retried by a gate.
                                        // Keep streaming tool activity, but defer the answer text
                                        // until the root reply is authoritative.
                                        if (type == EventType.SUMMARY) {
                                            if (source == null) awaitingFinalSummary.set(true);
                                            return Flux.empty();
                                        }
                                        boolean deferText =
                                                awaitingFinalSummary.get()
                                                        || (deferRootText && source == null);
                                        boolean includeText = !deferText;
                                        if (type == EventType.REASONING) {
                                            if (!deferText && source == null && event.isLast()) {
                                                streamedRootReply.set(event.getMessage());
                                            }
                                            if (!deferText
                                                    && !event.isLast()
                                                    && event.getMessage()
                                                            .hasContentBlocks(TextBlock.class)) {
                                                incrementalSources.add(source);
                                            } else if (event.isLast()
                                                    && incrementalSources.remove(source)) {
                                                includeText = false;
                                            }
                                        } else if (type == EventType.AGENT_RESULT) {
                                            incrementalSources.remove(source);
                                            if (source != null) return Flux.empty();
                                            Msg reply = event.getMessage();
                                            boolean includeBody =
                                                    deferText
                                                            || !sameReply(
                                                                    streamedRootReply.get(), reply);
                                            // Model middleware does not wrap direct tool output.
                                            if (reply.getGenerateReason()
                                                    == GenerateReason.TOOL_RETURN_DIRECT) {
                                                includeBody =
                                                        deferDirect || awaitingFinalSummary.get();
                                            }
                                            return resultChunks(
                                                    reply,
                                                    requestId,
                                                    model,
                                                    includeBody,
                                                    toolCalls);
                                        }
                                        Flux<ChatCompletionsChunk> chunks =
                                                contentChunks(
                                                        type,
                                                        event.getMessage().getContent(),
                                                        requestId,
                                                        model,
                                                        includeText,
                                                        event.isLast(),
                                                        toolCalls,
                                                        source);
                                        if (type == EventType.REASONING && event.isLast()) {
                                            toolCalls.finishTurn(source);
                                        }
                                        return chunks;
                                    });
                        });
    }

    private static boolean sameReply(Msg streamed, Msg reply) {
        return streamed != null
                && Objects.equals(streamed.getId(), reply.getId())
                && streamed.getContent().equals(reply.getContent());
    }

    /**
     * Convert an agent event to one or more streaming chunks.
     *
     * <p>A single event may produce multiple chunks if it contains both text and tool calls.
     *
     * @param event The agent event
     * @param requestId The request ID for tracking
     * @param model The model name
     * @return Flux of ChatCompletionsChunk objects
     */
    public Flux<ChatCompletionsChunk> convertEventToChunks(
            Event event, String requestId, String model) {
        Msg msg = event.getMessage();
        // Summary hooks see the candidate before the final answer gate can replace it.
        // Only publish the summary from the root's authoritative AGENT_RESULT.
        if (msg == null || event.getType() == EventType.SUMMARY) {
            return Flux.empty();
        }
        if (event.getType() == EventType.AGENT_RESULT) {
            if (event.getSource() != null) {
                return Flux.empty();
            }
            return resultChunks(
                    msg,
                    requestId,
                    model,
                    msg.getGenerateReason() == GenerateReason.MAX_ITERATIONS,
                    null);
        }
        return contentChunks(
                event.getType(),
                msg.getContent(),
                requestId,
                model,
                true,
                event.isLast(),
                null,
                event.getSource());
    }

    private Flux<ChatCompletionsChunk> resultChunks(
            Msg msg,
            String requestId,
            String model,
            boolean includeBody,
            StreamToolCalls toolCalls) {
        ChatCompletionsChunk finish =
                ChatCompletionsChunk.finishChunk(
                        requestId, model, ChatCompletionsResponseBuilder.finishReason(msg));
        return includeBody
                ? contentChunks(
                                EventType.AGENT_RESULT,
                                msg.getContent(),
                                requestId,
                                model,
                                true,
                                true,
                                toolCalls,
                                null)
                        .concatWithValues(finish)
                : Flux.just(finish);
    }

    private Flux<ChatCompletionsChunk> contentChunks(
            EventType type,
            List<ContentBlock> contentBlocks,
            String requestId,
            String model,
            boolean includeText,
            boolean complete,
            StreamToolCalls streamCalls,
            EventSource source) {
        if (contentBlocks == null || contentBlocks.isEmpty()) {
            return Flux.empty();
        }

        List<ChatCompletionsChunk> chunks = new ArrayList<>();

        // Extract text content
        if (includeText) {
            StringBuilder textBuilder = new StringBuilder();
            for (ContentBlock block : contentBlocks) {
                if (block instanceof TextBlock tb) {
                    textBuilder.append(tb.getText());
                }
            }
            if (!textBuilder.isEmpty()) {
                chunks.add(
                        ChatCompletionsChunk.textChunk(requestId, model, textBuilder.toString()));
            }
        }

        // Extract tool calls from reasoning events and final summary replies.
        if (type == EventType.REASONING || type == EventType.AGENT_RESULT) {
            List<ToolCall> toolCalls = new ArrayList<>();
            int toolCallIndex = 0;
            for (ContentBlock block : contentBlocks) {
                if (block instanceof ToolUseBlock) {
                    ToolUseBlock toolUseBlock = (ToolUseBlock) block;
                    if (streamCalls != null) {
                        ToolCall call =
                                streamCalls.delta(
                                        toolUseBlock,
                                        complete,
                                        source,
                                        type == EventType.AGENT_RESULT);
                        if (call != null) toolCalls.add(call);
                        continue;
                    }
                    // Prioritize content field (raw JSON string) over input map
                    // DashScope and some providers store arguments in content field
                    String argumentsJson = arguments(toolUseBlock, complete);
                    toolCalls.add(
                            new ToolCall(
                                    toolCallIndex,
                                    toolUseBlock.getId(),
                                    toolUseBlock.getName(),
                                    argumentsJson));
                    toolCallIndex++;
                }
            }

            if (!toolCalls.isEmpty()) {
                chunks.add(ChatCompletionsChunk.toolCallChunk(requestId, model, toolCalls));
            }
        }

        // Extract tool results (only for TOOL_RESULT events)
        if (type == EventType.TOOL_RESULT) {
            for (ContentBlock block : contentBlocks) {
                if (block instanceof ToolResultBlock) {
                    ToolResultBlock resultBlock = (ToolResultBlock) block;
                    String resultContent = extractToolResultContent(resultBlock);
                    chunks.add(
                            ChatCompletionsChunk.toolResultChunk(
                                    requestId,
                                    model,
                                    resultBlock.getId(),
                                    resultBlock.getName(),
                                    resultContent));
                }
            }
        }

        return Flux.fromIterable(chunks);
    }

    /** Per subscription: retain indices and whether raw argument deltas were emitted, not their contents. */
    private static class StreamToolCalls {
        private final Map<EventSource, Map<String, Call>> turns = new HashMap<>();
        private Set<String> lastRootCalls = Set.of();
        private int nextIndex;

        private static class Call {
            final int index;
            boolean sentArguments;

            Call(int index) {
                this.index = index;
            }
        }

        void finishTurn(EventSource source) {
            Map<String, Call> calls = turns.remove(source);
            if (source == null) lastRootCalls = calls == null ? Set.of() : calls.keySet();
        }

        ToolCall delta(ToolUseBlock block, boolean complete, EventSource source, boolean terminal) {
            String id = block.getId();
            if (terminal && lastRootCalls.contains(id)) return null;
            String arguments = block.getContent();
            // Without an ID, wait for the accumulated block (which has a resolved ID).
            if (!complete && (id == null || id.isEmpty())) return null;
            var calls = turns.computeIfAbsent(source, ignored -> new HashMap<>());
            boolean first = !calls.containsKey(id);
            var call = calls.computeIfAbsent(id, ignored -> new Call(nextIndex++));
            if (complete && call.sentArguments) return null;
            // Parsed input maps can be partial: only the accumulated map is append-safe.
            if (complete) arguments = arguments(block, true);
            if (arguments == null || arguments.isEmpty()) {
                if (!first) return null;
                arguments = "";
            } else {
                call.sentArguments = true;
            }
            return new ToolCall(
                    call.index, first ? id : null, first ? block.getName() : null, arguments);
        }
    }

    private static String arguments(ToolUseBlock block, boolean complete) {
        String content = block.getContent();
        if (content != null && !content.isEmpty()) return content;
        if (!complete && block.getInput().isEmpty()) return "";
        return serializeMapToJson(block.getInput());
    }

    /**
     * Create an error chunk.
     *
     * <p>This can be used by framework adapters to handle errors in a consistent way.
     *
     * @param error The error that occurred
     * @param requestId The request ID for tracking
     * @param model The model name
     * @return A ChatCompletionsChunk representing the error
     */
    public ChatCompletionsChunk createErrorChunk(Throwable error, String requestId, String model) {
        String errorMessage = error != null ? error.getMessage() : "Unknown error occurred";
        return ChatCompletionsChunk.textChunk(requestId, model, "Error: " + errorMessage);
    }

    /**
     * Extract content from a ToolResultBlock.
     *
     * <p>Concatenates all TextBlock content from the tool result's output.
     *
     * @param resultBlock The tool result block
     * @return The extracted content as a string
     */
    private String extractToolResultContent(ToolResultBlock resultBlock) {
        if (resultBlock.getOutput() == null || resultBlock.getOutput().isEmpty()) {
            return "";
        }

        StringBuilder contentBuilder = new StringBuilder();
        for (ContentBlock outputBlock : resultBlock.getOutput()) {
            if (outputBlock instanceof TextBlock) {
                String text = ((TextBlock) outputBlock).getText();
                if (text != null && !text.isEmpty()) {
                    contentBuilder.append(text);
                }
            }
        }
        return contentBuilder.toString();
    }

    /**
     * Serialize a Map to a JSON string.
     *
     * @param map The map to serialize
     * @return JSON string representation, or "{}" if serialization fails
     */
    private static String serializeMapToJson(Map<String, Object> map) {
        if (map == null || map.isEmpty()) {
            return "{}";
        }
        try {
            return OBJECT_MAPPER.writeValueAsString(map);
        } catch (JsonProcessingException e) {
            return "{}";
        }
    }
}
