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
package io.agentscope.core.model;

import io.agentscope.core.formatter.ResponseFormat;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.transport.HttpTransportException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SynchronousSink;

/** State for one subscription. Only normal completion may start another request. */
final class TextContinuation {
    private static final String INCOMPLETE_REASON = "openai.response.incomplete_reason";
    private final ChatModelBase model;
    private final List<ToolSchema> tools;
    private final GenerateOptions options;
    private final boolean streaming;
    private final List<ContentBlock> buffered = new ArrayList<>();
    private final StringBuilder text = new StringBuilder();
    private final Map<String, Object> metadata = new HashMap<>();
    private final List<Msg> messages;
    private String prefix = "";
    private int attempts;
    private String id;
    private String reason;
    private ChatUsage total;
    private ChatUsage usage;
    private String previousReason;
    private Object previousDetail;
    private boolean hasToolUse;
    private boolean failed;

    TextContinuation(
            ChatModelBase model,
            List<Msg> messages,
            List<ToolSchema> tools,
            GenerateOptions options) {
        this.model = model;
        this.messages = messages == null ? List.of() : List.copyOf(messages);
        this.tools = tools == null ? null : List.copyOf(tools);
        this.options = options;
        // Hold structured content until the provider confirms it was not truncated.
        this.streaming = !isStructured(options) && !Boolean.FALSE.equals(options.getStream());
    }

    static boolean hasExplicitInput(GenerateOptions options) {
        Map<String, Object> body = options.getAdditionalBodyParams();
        return body.containsKey("input")
                || body.containsKey("messages")
                || body.containsKey("contents");
    }

    static boolean isStructured(GenerateOptions options) {
        if (options.getResponseFormat() != null
                && !"text".equals(options.getResponseFormat().getType())) return true;
        Map<String, Object> body = options.getAdditionalBodyParams();
        return isStructuredFormat(body.get("response_format"))
                || (body.get("text") instanceof Map<?, ?> text
                        && isStructuredFormat(text.get("format")));
    }

    private static boolean isStructuredFormat(Object raw) {
        if (raw instanceof Map<?, ?> format) raw = format.get("type");
        if (raw instanceof ResponseFormat format) raw = format.getType();
        return raw != null && !"text".equals(raw);
    }

    Flux<ChatResponse> stream() {
        return Flux.defer(
                        () ->
                                attempts == 0
                                        ? model.doStream(messages, tools, options)
                                        : model.nativePrefix(messages, prefix, tools, options))
                .onErrorResume(this::recover)
                .handle(this::accept)
                .repeat(this::advance)
                .concatWith(Mono.defer(this::terminal));
    }

    private Flux<ChatResponse> recover(Throwable error) {
        if (attempts == 0
                || hasToolUse
                || !(error instanceof ModelException
                        || error instanceof HttpTransportException
                        || error instanceof TimeoutException
                        || error instanceof java.io.IOException)) return Flux.error(error);
        failed = true;
        return Flux.empty();
    }

    private void accept(ChatResponse frame, SynchronousSink<ChatResponse> sink) {
        if (id == null) {
            id = frame.getId();
            if (id == null || id.isBlank()) id = UUID.randomUUID().toString();
        }
        if (frame.getFinishReason() != null && !frame.getFinishReason().isBlank()) {
            reason = frame.getFinishReason();
        }
        if (frame.getUsage() != null) usage = frame.getUsage();
        Map<String, Object> details = frame.getMetadata() == null ? Map.of() : frame.getMetadata();
        metadata.putAll(details);
        List<ContentBlock> blocks = frame.getContent() == null ? List.of() : frame.getContent();
        for (ContentBlock block : blocks) {
            if (block instanceof TextBlock t) text.append(t.getText());
            else if (block instanceof ToolUseBlock) hasToolUse = true;
        }
        if (!streaming) {
            buffered.addAll(blocks);
        } else if (!blocks.isEmpty()) {
            if (details.containsKey(INCOMPLETE_REASON)) {
                details = new HashMap<>(details);
                details.remove(INCOMPLETE_REASON);
            }
            sink.next(new ChatResponse(id, blocks, null, details, null));
        }
    }

    private boolean advance() {
        // Usage frames are cumulative within one request, not token deltas.
        total = add(total, usage);
        if (failed
                || (attempts > 0
                        && text.isEmpty()
                        && !hasToolUse
                        && (reason == null || "stop".equalsIgnoreCase(reason)))) {
            reason = previousReason;
            if (previousDetail != null) metadata.put(INCOMPLETE_REASON, previousDetail);
            metadata.put("continuation_failed", true);
            return false;
        }
        if (!FinishReasons.indicatesOutputLimit(reason, metadata)) return false;
        if (isStructured(options)) throw new StructuredOutputError();
        // Never replay tool calls. Only text contributes to the continuation prefix.
        if (hasToolUse || attempts >= options.getMaxContinuations() || text.isEmpty()) return false;
        prefix += text.toString();
        previousReason = reason;
        previousDetail = metadata.get(INCOMPLETE_REASON);
        attempts++;
        text.setLength(0);
        usage = null;
        reason = null;
        metadata.clear();
        return true;
    }

    private Mono<ChatResponse> terminal() {
        if (id == null || (streaming && total == null && reason == null && metadata.isEmpty()))
            return Mono.empty();
        return Mono.just(new ChatResponse(id, mergedContent(), total, metadata, reason));
    }

    private List<ContentBlock> mergedContent() {
        if (streaming) return List.of();
        List<ContentBlock> result = new ArrayList<>();
        StringBuilder adjacent = new StringBuilder();
        for (ContentBlock block : buffered) {
            if (block instanceof TextBlock t) {
                adjacent.append(t.getText());
            } else {
                flush(result, adjacent);
                result.add(block);
            }
        }
        flush(result, adjacent);
        return result;
    }

    private static void flush(List<ContentBlock> result, StringBuilder text) {
        if (!text.isEmpty()) {
            result.add(TextBlock.builder().text(text.toString()).build());
            text.setLength(0);
        }
    }

    private static ChatUsage add(ChatUsage a, ChatUsage b) {
        if (a == null) return b;
        if (b == null) return a;
        return new ChatUsage(
                a.getInputTokens() + b.getInputTokens(),
                a.getOutputTokens() + b.getOutputTokens(),
                a.getCachedTokens() + b.getCachedTokens(),
                a.getCacheCreationTokens() + b.getCacheCreationTokens(),
                a.getReasoningTokens() + b.getReasoningTokens(),
                a.getToolUsePromptTokens() + b.getToolUsePromptTokens(),
                a.getTime() + b.getTime());
    }
}
