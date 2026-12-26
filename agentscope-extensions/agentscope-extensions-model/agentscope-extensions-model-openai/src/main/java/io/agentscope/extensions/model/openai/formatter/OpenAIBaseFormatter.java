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
package io.agentscope.extensions.model.openai.formatter;

import io.agentscope.core.formatter.AbstractBaseFormatter;
import io.agentscope.core.internal.PromptCacheMetadata;
import io.agentscope.core.message.Msg;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.extensions.model.openai.dto.OpenAIContentPart;
import io.agentscope.extensions.model.openai.dto.OpenAIMessage;
import io.agentscope.extensions.model.openai.dto.OpenAIRequest;
import io.agentscope.extensions.model.openai.dto.OpenAIResponse;
import io.agentscope.extensions.model.openai.dto.OpenAITool;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Base formatter for OpenAI Chat Completion HTTP API.
 * Provides common functionality for both single-agent and multi-agent formatters.
 *
 * <p>Subclasses must implement:
 * <ul>
 *   <li>{@link #doFormat(List)} - Convert messages to OpenAI format
 *   <li>{@link #applyOptions(OpenAIRequest, GenerateOptions, GenerateOptions)} - Apply generation options
 *   <li>{@link #applyTools(OpenAIRequest, List)} - Apply tool schemas
 *   <li>{@link #applyToolChoice(OpenAIRequest, ToolChoice)} - Apply tool choice configuration
 * </ul>
 */
public abstract class OpenAIBaseFormatter
        extends AbstractBaseFormatter<OpenAIMessage, OpenAIResponse, OpenAIRequest> {

    private static final Logger log = LoggerFactory.getLogger(OpenAIBaseFormatter.class);

    private static final Map<String, String> EPHEMERAL_CACHE_CONTROL = Map.of("type", "ephemeral");
    private static final int MAX_CACHE_MARKERS = 4;

    protected final OpenAIMessageConverter messageConverter;
    protected final OpenAIResponseParser responseParser;

    protected OpenAIBaseFormatter() {
        this.messageConverter =
                new OpenAIMessageConverter(
                        this::extractTextContent, this::convertToolResultToString);
        this.responseParser = new OpenAIResponseParser();
    }

    @Override
    public ChatResponse parseResponse(OpenAIResponse response, Instant startTime) {
        return responseParser.parseResponse(response, startTime);
    }

    /**
     * Apply generation options to the request.
     * Subclasses implement provider-specific option handling.
     *
     * @param request OpenAI request DTO
     * @param options Generation options to apply
     * @param defaultOptions Default options to use if options parameter is null
     */
    @Override
    public abstract void applyOptions(
            OpenAIRequest request, GenerateOptions options, GenerateOptions defaultOptions);

    /**
     * Apply tool schemas to the request.
     * Subclasses implement provider-specific tool handling.
     *
     * @param request OpenAI request DTO
     * @param tools List of tool schemas to apply (may be null or empty)
     */
    @Override
    public abstract void applyTools(OpenAIRequest request, List<ToolSchema> tools);

    /**
     * Apply tool choice configuration to the request.
     * Subclasses implement provider-specific tool choice handling.
     *
     * @param request OpenAI request DTO
     * @param toolChoice Tool choice configuration (null means auto)
     */
    @Override
    public abstract void applyToolChoice(OpenAIRequest request, ToolChoice toolChoice);

    /**
     * Apply tool schemas with provider context.
     * Default implementation delegates to {@link #applyTools(OpenAIRequest, List)}.
     *
     * @param request OpenAI request DTO
     * @param tools Tool schemas to apply
     * @param baseUrl API base URL (ignored by default)
     * @param modelName Model name (ignored by default)
     */
    @Override
    public void applyTools(
            OpenAIRequest request, List<ToolSchema> tools, String baseUrl, String modelName) {
        applyTools(request, tools);
    }

    /**
     * Apply tool choice with provider context.
     * Default implementation delegates to {@link #applyToolChoice(OpenAIRequest, ToolChoice)}.
     *
     * @param request OpenAI request DTO
     * @param toolChoice Tool choice configuration
     * @param baseUrl API base URL (ignored by default)
     * @param modelName Model name (ignored by default)
     */
    @Override
    public void applyToolChoice(
            OpenAIRequest request, ToolChoice toolChoice, String baseUrl, String modelName) {
        applyToolChoice(request, toolChoice);
    }

    /**
     * Build a basic OpenAIRequest.
     *
     * @param model Model name
     * @param messages Formatted OpenAI messages
     * @param stream Whether to enable streaming
     * @return Basic OpenAIRequest
     */
    public OpenAIRequest buildRequest(String model, List<OpenAIMessage> messages, boolean stream) {
        return OpenAIRequest.builder().model(model).messages(messages).stream(stream).build();
    }

    /**
     * Build a complete OpenAIRequest with full configuration.
     * This method is provided for convenience but usage via the standard Formatter interface
     * (instantiating request manually and calling apply methods) is preferred in generic code.
     *
     * @param model Model name
     * @param messages Formatted OpenAI messages
     * @param stream Whether to enable streaming
     * @param options Generation options
     * @param defaultOptions Default generation options
     * @param tools Tool schemas
     * @param toolChoice Tool choice configuration
     * @return Complete OpenAIRequest ready for API call
     */
    public OpenAIRequest buildRequest(
            String model,
            List<OpenAIMessage> messages,
            boolean stream,
            GenerateOptions options,
            GenerateOptions defaultOptions,
            List<ToolSchema> tools,
            ToolChoice toolChoice) {

        OpenAIRequest request =
                OpenAIRequest.builder().model(model).messages(messages).stream(stream).build();

        applyOptions(request, options, defaultOptions);
        ToolChoice effectiveToolChoice =
                resolveBuildRequestToolChoice(toolChoice, options, defaultOptions);
        if (effectiveToolChoice != null && !effectiveToolChoice.allowedTools().isEmpty()) {
            validateNoConflictingBodyParams(request.getExtraParams());
        }
        List<ToolSchema> effectiveTools =
                ToolChoice.validateAndFilterTools(tools, effectiveToolChoice, true);
        applyTools(request, effectiveTools);

        if (effectiveToolChoice != null) {
            applyToolChoice(request, effectiveToolChoice);
        }

        return request;
    }

    private static ToolChoice resolveBuildRequestToolChoice(
            ToolChoice explicitToolChoice,
            GenerateOptions options,
            GenerateOptions defaultOptions) {
        if (explicitToolChoice != null) {
            return explicitToolChoice;
        }
        ToolChoice fromOptions =
                options != null && options.getToolChoice() != null
                        ? options.getToolChoice()
                        : (defaultOptions != null ? defaultOptions.getToolChoice() : null);
        if (fromOptions != null && !fromOptions.allowedTools().isEmpty()) {
            return fromOptions;
        }
        return null;
    }

    /**
     * Rejects conflicting raw {@code tools} or {@code tool_choice} overrides when a tool subset
     * whitelist is active.
     *
     * @param bodyParams additional body parameters to inspect (may be null)
     * @throws IllegalArgumentException if {@code tools} or {@code tool_choice} is present
     */
    public static void validateNoConflictingBodyParams(Map<String, Object> bodyParams) {
        if (bodyParams != null
                && (bodyParams.containsKey("tools") || bodyParams.containsKey("tool_choice"))) {
            throw new IllegalArgumentException(
                    "Additional body parameters 'tools' and 'tool_choice' conflict with"
                            + " ToolChoice.allowedTools()");
        }
    }

    /**
     * Validates {@code toolChoice} against the tools currently on {@code request} and filters them
     * to {@link ToolChoice#allowedTools()} while preserving original tool order.
     *
     * @param request the OpenAI request to validate and filter
     * @param toolChoice the requested tool choice (may be null)
     * @throws IllegalArgumentException if any referenced tool name is unknown, conflicts with the
     *     subset, or conflicts with raw body parameter overrides
     */
    protected static void validateAndFilterRequestTools(
            OpenAIRequest request, ToolChoice toolChoice) {
        if (toolChoice == null) {
            return;
        }
        List<String> allowedTools = toolChoice.allowedTools();
        if (!allowedTools.isEmpty()) {
            validateNoConflictingBodyParams(request.getExtraParams());
        }
        List<OpenAITool> currentTools = request.getTools();
        List<String> available =
                currentTools == null
                        ? List.of()
                        : currentTools.stream()
                                .filter(t -> t != null && t.getFunction() != null)
                                .map(t -> t.getFunction().getName())
                                .filter(Objects::nonNull)
                                .toList();
        ToolChoice.validateToolChoice(toolChoice, available);
        if (!allowedTools.isEmpty() && currentTools != null && !currentTools.isEmpty()) {
            Set<String> allowed = new HashSet<>(allowedTools);
            request.setTools(
                    currentTools.stream()
                            .filter(
                                    t ->
                                            t != null
                                                    && t.getFunction() != null
                                                    && allowed.contains(t.getFunction().getName()))
                            .toList());
        }
    }

    static void setCacheControlOnContent(OpenAIMessage message) {
        OpenAIContentPart lastPart = getOrCreateLastContentPart(message);
        if (lastPart != null && lastPart.getCacheControl() == null) {
            lastPart.setCacheControl(EPHEMERAL_CACHE_CONTROL);
        }
    }

    private static OpenAIContentPart getOrCreateLastContentPart(OpenAIMessage message) {
        Object content = message.getContent();
        if (content instanceof String text && !text.isEmpty()) {
            OpenAIContentPart textPart = OpenAIContentPart.text(text);
            message.setContent(List.of(textPart));
            return textPart;
        }
        return lastCacheableContentPart(content);
    }

    private static OpenAIContentPart lastCacheableContentPart(Object content) {
        if (content instanceof List<?> parts) {
            for (int i = parts.size() - 1; i >= 0; i--) {
                if (parts.get(i) instanceof OpenAIContentPart part
                        && (part.getText() == null || !part.getText().isEmpty())) {
                    return part;
                }
            }
        }
        return null;
    }

    static Boolean cacheControlDirective(Msg msg) {
        return PromptCacheMetadata.directive(msg);
    }

    static void applyAutomaticCacheControl(
            List<OpenAIMessage> messages, List<Boolean> cacheDirectives, GenerateOptions options) {
        if (messages == null
                || messages.isEmpty()
                || options == null
                || !Boolean.TRUE.equals(options.getCacheControl())) {
            return;
        }
        if (messages.size() != cacheDirectives.size()) {
            throw new IllegalStateException(
                    "Cache-control directives do not match formatted messages");
        }

        int markerCount = countCacheMarkers(messages);
        if (markerCount > MAX_CACHE_MARKERS) {
            log.warn(
                    "Request contains {} explicit cache_control markers; provider uses the last {};"
                            + " skipping automatic markers",
                    markerCount,
                    MAX_CACHE_MARKERS);
            return;
        }

        LinkedHashSet<Integer> candidates = new LinkedHashSet<>();
        for (int i = messages.size() - 1; i >= 0; i--) {
            OpenAIMessage message = messages.get(i);
            if ("system".equals(message.getRole())) {
                continue;
            }
            Boolean directive = cacheDirectives.get(i);
            if (!hasCacheableContent(message)) {
                continue;
            }
            if (Boolean.TRUE.equals(directive)) {
                break;
            }
            if (shouldAutoCache(directive)) {
                candidates.add(i);
                break;
            }
        }
        for (int i = 0; i < messages.size(); i++) {
            OpenAIMessage message = messages.get(i);
            if ("system".equals(message.getRole())
                    && shouldAutoCache(cacheDirectives.get(i))
                    && hasCacheableContent(message)) {
                candidates.add(i);
            }
        }

        for (Integer index : candidates) {
            if (markerCount >= MAX_CACHE_MARKERS) {
                break;
            }
            setCacheControlOnContent(messages.get(index));
            markerCount++;
        }
    }

    private static boolean hasCacheableContent(OpenAIMessage message) {
        if (message == null) {
            return false;
        }
        Object content = message.getContent();
        if (content instanceof String text) {
            return !text.isEmpty();
        }
        return lastCacheableContentPart(content) != null;
    }

    private static boolean shouldAutoCache(Boolean directive) {
        return directive == null;
    }

    private static int countCacheMarkers(List<OpenAIMessage> messages) {
        int count = 0;
        for (OpenAIMessage message : messages) {
            Object content = message.getContent();
            if (content instanceof List<?> parts) {
                for (Object part : parts) {
                    if (part instanceof OpenAIContentPart contentPart
                            && contentPart.getCacheControl() != null) {
                        count++;
                    }
                }
            }
        }
        return count;
    }
}
