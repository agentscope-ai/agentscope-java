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

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.tool.ToolValidator;
import io.agentscope.core.util.JacksonJsonCodec;
import io.agentscope.core.util.JsonSchemaUtils;
import io.agentscope.core.util.JsonUtils;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import reactor.core.publisher.Mono;

/** One subscription's schema, messages and fallback policy. */
final class StructuredOutputGenerator<T> {
    private static final ToolChoice.Specific FORCED =
            new ToolChoice.Specific("generate_structured_output");
    private final Model model;
    private final List<Msg> messages;
    private final Class<T> type;
    private final GenerateOptions options;
    private final ToolSchema tool;

    StructuredOutputGenerator(
            Model model, List<Msg> messages, Class<T> type, GenerateOptions options) {
        if (messages == null || messages.isEmpty() || type == null) {
            throw new IllegalArgumentException("Messages and output type are required");
        }
        this.model = model;
        this.messages = List.copyOf(messages);
        this.type = type;
        this.options =
                GenerateOptions.mergeOptions(
                        GenerateOptions.builder().maxContinuations(0).build(), options);
        this.tool =
                ToolSchema.builder()
                        .name(
                                this.options.getToolChoice() instanceof ToolChoice.Specific named
                                        ? named.toolName()
                                        : FORCED.toolName())
                        .description("Return the requested structured result.")
                        .parameters(JsonSchemaUtils.generateSchemaFromClass(type))
                        .build();
    }

    Mono<StructuredResponse<T>> generate() {
        if (options.getToolChoice() != null) {
            return request(options);
        }
        var forced = options.withToolChoice(FORCED);
        var auto =
                request(options.withToolChoice(new ToolChoice.Auto()))
                        .onErrorResume(this::canFallback, error -> retryWithoutThinking(forced));
        return tryNamedTool(forced, auto);
    }

    private Mono<StructuredResponse<T>> retryWithoutThinking(GenerateOptions forced) {
        var prompt = request(options.withToolChoice(null));
        if (!model.canDisableThinking(options)) return prompt;
        var disabled =
                GenerateOptions.mergeOptions(
                        GenerateOptions.builder().enableThinking(false).build(), forced);
        return tryNamedTool(disabled, prompt);
    }

    private Mono<StructuredResponse<T>> tryNamedTool(
            GenerateOptions forced, Mono<StructuredResponse<T>> fallback) {
        if (!model.supportsToolChoiceSpecific(forced)) return fallback;
        return request(forced).onErrorResume(this::canFallback, error -> fallback);
    }

    private boolean canFallback(Throwable error) {
        return error instanceof StructuredOutputError
                || error instanceof StructuredOutputException
                || model.isToolChoiceRejected(error);
    }

    private Mono<StructuredResponse<T>> request(GenerateOptions effective) {
        return Mono.defer(
                () -> {
                    ToolChoice choice = effective.getToolChoice();
                    boolean prompt = choice == null || choice instanceof ToolChoice.None;
                    // The provider applies ExecutionConfig to this strategy's transport attempts.
                    return model.stream(
                                    prompt ? promptMessages() : messages,
                                    prompt ? List.of() : List.of(tool),
                                    effective)
                            .collect(ResponseBuffer::new, ResponseBuffer::add)
                            .map(buffer -> parse(buffer.finish(), prompt));
                });
    }

    private List<Msg> promptMessages() {
        List<Msg> request = new ArrayList<>(messages);
        request.add(
                new UserMessage(
                        "Return only a JSON object matching this schema:\n"
                                + JsonUtils.getJsonCodec().toJson(tool.getParameters())));
        return request;
    }

    private StructuredResponse<T> parse(ChatResponse raw, boolean prompt) {
        JsonNode value = extract(raw.getContent(), prompt);
        String error = ToolValidator.validateJsonOutput(value, tool.getParameters());
        if (error != null) {
            throw new StructuredOutputException("Invalid structured output: " + error);
        }
        try {
            var codec = JsonUtils.getJsonCodec();
            T data =
                    codec instanceof JacksonJsonCodec jackson
                            ? jackson.getObjectMapper()
                                    .readerFor(type)
                                    .without(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                                    .readValue(value)
                            : codec.convertValue(value, type);
            return new StructuredResponse<>(data, raw);
        } catch (IOException | RuntimeException e) {
            throw new StructuredOutputException(
                    "Cannot bind structured output to " + type.getName(), e);
        }
    }

    /** One call may span many chunks. Its ID and name may arrive after the first fragment. */
    private JsonNode extract(List<ContentBlock> blocks, boolean prompt) {
        if (blocks == null) throw new StructuredOutputException("Empty model response");
        StringBuilder json = new StringBuilder();
        Map<String, Object> input = new LinkedHashMap<>();
        String callId = null;
        boolean named = false;
        for (ContentBlock block : blocks) {
            if (block instanceof ToolUseBlock call) {
                if (prompt || call.hasMalformedArguments()) {
                    throw new StructuredOutputException("Unexpected or malformed tool call");
                }
                String name = call.getName();
                boolean hasId = call.getId() != null && !call.getId().isEmpty();
                if (tool.getName().equals(name)) {
                    // Without a shared ID two named argument maps cannot be treated as deltas.
                    if (named
                            && (callId == null || !hasId)
                            && !input.isEmpty()
                            && !call.getInput().isEmpty()) {
                        throw new StructuredOutputException("Expected a single tool call");
                    }
                    named = true;
                } else if (name != null
                        && !name.isEmpty()
                        && !"__fragment__".equals(name)
                        && !"__pending__".equals(name)) {
                    throw new StructuredOutputException("Unexpected tool name");
                }
                if (hasId) {
                    if (callId != null && !callId.equals(call.getId())) {
                        throw new StructuredOutputException("Expected a single tool call");
                    }
                    callId = call.getId();
                }
                if (call.getContent() != null) json.append(call.getContent());
                for (var arg : call.getInput().entrySet()) {
                    if (arg.getValue() == null) input.putIfAbsent(arg.getKey(), null);
                    else input.put(arg.getKey(), arg.getValue());
                }
            } else if (prompt && block instanceof TextBlock part && part.getText() != null) {
                json.append(part.getText());
            }
        }
        if (!prompt && !named) {
            throw new StructuredOutputException("Expected a " + tool.getName() + " call");
        }
        // Raw JSON preserves explicit nulls. A provider may instead supply only a parsed map.
        String raw = json.toString();
        return decode(!prompt && raw.isBlank() ? "{}" : raw, input);
    }

    private JsonNode decode(String raw, Map<String, Object> input) {
        var codec = JsonUtils.getJsonCodec();
        try {
            JsonNode value;
            if (codec instanceof JacksonJsonCodec jackson) {
                // Validate and parse in one pass. Keep decimals exact without changing the
                // shared mapper's settings for ordinary model calls.
                value =
                        jackson.getObjectMapper()
                                .readerFor(JsonNode.class)
                                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                                .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                                .readValue(raw);
            } else {
                if (!JsonUtils.isValidJsonObject(raw))
                    throw new IllegalArgumentException("Invalid JSON");
                value = codec.fromJson(raw, JsonNode.class);
            }
            if (value == null || !value.isObject())
                throw new IllegalArgumentException("Expected object");
            return value.isEmpty() && !input.isEmpty()
                    ? codec.convertValue(input, JsonNode.class)
                    : value;
        } catch (IOException | RuntimeException e) {
            throw new StructuredOutputException("Expected a single JSON object", e);
        }
    }

    /** Keep the original blocks without retaining every stream envelope. */
    private static final class ResponseBuffer {
        private final List<ContentBlock> content = new ArrayList<>();
        private final Map<String, Object> metadata = new LinkedHashMap<>();
        private ChatResponse first;
        private boolean multiple;
        private String id;
        private String reason;
        private ChatUsage usage;
        private boolean sawIncomplete;
        private boolean truncated;

        void add(ChatResponse chunk) {
            if (first == null) first = chunk;
            else multiple = true;
            if (id == null || id.isBlank()) id = chunk.getId();
            if (chunk.getContent() != null) content.addAll(chunk.getContent());
            if (chunk.getMetadata() != null) metadata.putAll(chunk.getMetadata());
            if (chunk.getUsage() != null) usage = chunk.getUsage();
            if (chunk.getFinishReason() != null) reason = chunk.getFinishReason();
            // The cause of an incomplete response can arrive after a later stop chunk.
            sawIncomplete |= "incomplete".equalsIgnoreCase(chunk.getFinishReason());
            truncated |=
                    FinishReasons.indicatesOutputLimit(chunk.getFinishReason(), metadata)
                            || (sawIncomplete
                                    && FinishReasons.indicatesOutputLimit("incomplete", metadata));
        }

        ChatResponse finish() {
            if (first == null) throw new StructuredOutputException("Empty model response");
            if (truncated) throw new StructuredOutputError();
            return multiple ? new ChatResponse(id, content, usage, metadata, reason) : first;
        }
    }
}
