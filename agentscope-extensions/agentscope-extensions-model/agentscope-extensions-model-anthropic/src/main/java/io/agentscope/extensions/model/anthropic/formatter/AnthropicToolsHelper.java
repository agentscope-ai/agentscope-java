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

import static com.anthropic.models.messages.ToolChoice.ofAny;
import static com.anthropic.models.messages.ToolChoice.ofAuto;
import static com.anthropic.models.messages.ToolChoice.ofNone;
import static com.anthropic.models.messages.ToolChoice.ofTool;

import com.anthropic.core.JsonMissing;
import com.anthropic.core.JsonObject;
import com.anthropic.core.JsonString;
import com.anthropic.core.JsonValue;
import com.anthropic.core.ObjectMappers;
import com.anthropic.models.messages.CacheControlEphemeral;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.ContentBlockSourceContent;
import com.anthropic.models.messages.DocumentBlockParam;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.SearchResultBlockParam;
import com.anthropic.models.messages.TextBlockParam;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.ToolChoiceAny;
import com.anthropic.models.messages.ToolChoiceAuto;
import com.anthropic.models.messages.ToolChoiceNone;
import com.anthropic.models.messages.ToolChoiceTool;
import com.anthropic.models.messages.ToolResultBlockParam;
import com.anthropic.models.messages.ToolUnion;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.extensions.model.anthropic.tool.AnthropicServerTool;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Helper class for tool registration and option application for Anthropic API.
 */
public class AnthropicToolsHelper {

    private static final Logger log = LoggerFactory.getLogger(AnthropicToolsHelper.class);
    private static final String API_VERSION_HEADER = "anthropic-version";
    private static final String DEFAULT_API_VERSION = "2026-10-21";
    private static final Set<String> SAMPLING_FIELDS = Set.of("temperature", "top_p", "top_k");

    /**
     * Apply tools to the message create params builder.
     *
     * @param builder The message create params builder
     * @param tools List of tool schemas
     * @param options Generate options containing tool choice
     */
    public static void applyTools(
            MessageCreateParams.Builder builder, List<ToolSchema> tools, GenerateOptions options) {
        applyTools(builder, tools, options, null);
    }

    /**
     * Apply tools to the message create params builder with an optional cache TTL.
     *
     * @param builder The message create params builder
     * @param tools List of tool schemas
     * @param options Generate options containing tool choice
     * @param cacheTtl TTL for ephemeral cache control (null/empty for default 5m)
     */
    public static void applyTools(
            MessageCreateParams.Builder builder,
            List<ToolSchema> tools,
            GenerateOptions options,
            String cacheTtl) {
        applyTools(builder, tools, List.of(), options, cacheTtl);
    }

    /**
     * Applies client tools and Anthropic server tools as one tool set.
     *
     * <p>Anthropic selects tools by name, so the combined set is validated before anything is
     * added to the request. Tool choice and parallel-tool-use options are resolved only after the
     * complete set has been assembled.
     *
     * @param builder the Anthropic request builder
     * @param tools client tool schemas
     * @param serverTools Anthropic built-in server tools
     * @param options effective generation options
     * @param cacheTtl TTL for prompt-caching markers
     */
    public static void applyTools(
            MessageCreateParams.Builder builder,
            List<ToolSchema> tools,
            List<AnthropicServerTool> serverTools,
            GenerateOptions options,
            String cacheTtl) {
        applyToolsWithCacheMarker(
                builder,
                tools,
                serverTools,
                options,
                null,
                AnthropicBaseFormatter.buildCacheControl(cacheTtl));
    }

    static void applyToolsWithCacheMarker(
            MessageCreateParams.Builder builder,
            List<ToolSchema> tools,
            List<AnthropicServerTool> serverTools,
            GenerateOptions options,
            GenerateOptions defaultOptions,
            CacheControlEphemeral automaticCacheControl) {
        GenerateOptions thinkingOptions = resolveThinkingOptions(options, defaultOptions);
        options = GenerateOptions.mergeOptions(options, defaultOptions);
        List<ToolSchema> clientTools = tools != null ? tools : List.of();
        List<AnthropicServerTool> anthropicServerTools =
                serverTools != null ? serverTools : List.of();
        if (clientTools.isEmpty() && anthropicServerTools.isEmpty()) {
            return;
        }

        validateToolNames(clientTools, anthropicServerTools);

        boolean cacheControlEnabled =
                options != null && Boolean.TRUE.equals(options.getCacheControl());

        for (AnthropicServerTool serverTool : anthropicServerTools) {
            builder.addTool(serverTool.toToolUnion());
        }

        int lastEagerToolIndex = -1;
        if (cacheControlEnabled) {
            for (int i = 0; i < clientTools.size(); i++) {
                if (!Boolean.TRUE.equals(clientTools.get(i).getDeferLoading()))
                    lastEagerToolIndex = i;
            }
        }
        // Deferred tool definitions cannot carry cache_control.
        if (!clientTools.isEmpty()) {
            for (int i = 0; i < clientTools.size(); i++) {
                ToolSchema schema = clientTools.get(i);
                Tool.Builder toolBuilder =
                        Tool.builder()
                                .name(schema.getName())
                                .description(schema.getDescription())
                                .inputSchema(convertToJsonValue(schema.getParameters()));

                if (schema.getDeferLoading() != null) {
                    toolBuilder.deferLoading(schema.getDeferLoading());
                }
                if (cacheControlEnabled && i == lastEagerToolIndex) {
                    toolBuilder.cacheControl(automaticCacheControl);
                }

                builder.addTool(toolBuilder.build());
            }
        }

        // Resolve effective parallelToolCalls and toolChoice
        Boolean parallelToolCalls = options != null ? options.getParallelToolCalls() : null;
        ToolChoice toolChoice = options != null ? options.getToolChoice() : null;

        // Manual thinking cannot be combined with forced tool use, including ReActAgent's
        // structured-output retry. Keep thinking unchanged for the entire tool-use turn.
        if ((toolChoice instanceof ToolChoice.Required || toolChoice instanceof ToolChoice.Specific)
                && isManualThinking(thinkingOptions)) {
            log.debug("Using auto tool choice because Anthropic manual thinking is enabled");
            toolChoice = new ToolChoice.Auto();
        }

        if (toolChoice != null) {
            // Explicit tool choice — pass parallelToolCalls along
            applyToolChoice(builder, toolChoice, parallelToolCalls);
        } else if (parallelToolCalls != null) {
            // No explicit tool choice, but parallelToolCalls is set —
            // Anthropic requires disable_parallel_tool_use to be inside a tool_choice object,
            // so we create an implicit Auto with disableParallelToolUse
            applyToolChoice(builder, new ToolChoice.Auto(), parallelToolCalls);
        }
    }

    private static void validateToolNames(
            List<ToolSchema> clientTools, List<AnthropicServerTool> serverTools) {
        Set<String> names = new HashSet<>();
        for (ToolSchema tool : clientTools) {
            if (!names.add(tool.getName())) {
                throw duplicateToolName(tool.getName());
            }
        }
        for (AnthropicServerTool tool : serverTools) {
            String name = tool.getName();
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("Anthropic server tool name must not be blank");
            }
            if (!names.add(name)) {
                throw duplicateToolName(name);
            }
        }
    }

    private static IllegalArgumentException duplicateToolName(String name) {
        return new IllegalArgumentException(
                "Anthropic tool names must be unique; duplicate tool name: " + name);
    }

    /**
     * Convert tool parameters map to Anthropic JsonValue.
     */
    private static JsonValue convertToJsonValue(Object parameters) {
        try {
            return AnthropicJson.fromToolSchema(parameters);
        } catch (Exception e) {
            log.error("Failed to convert tool parameters to JsonValue", e);
            return JsonValue.from(null);
        }
    }

    /**
     * Apply tool choice to the builder.
     *
     * <p>Anthropic has no top-level {@code parallel_tool_calls} field. Instead, parallel tool
     * use is controlled via the {@code disable_parallel_tool_use} sub-field inside the {@code
     * tool_choice} object. The mapping is {@code disable_parallel_tool_use = !parallelToolCalls}.
     * {@link ToolChoiceNone} does not support this sub-field, so it is ignored in that case.
     *
     * @param parallelToolCalls the effective {@code parallelToolCalls} option, or {@code null} to
     *     leave Anthropic's default behavior unchanged
     */
    private static void applyToolChoice(
            MessageCreateParams.Builder builder, ToolChoice toolChoice, Boolean parallelToolCalls) {
        boolean disableParallel = parallelToolCalls != null && !parallelToolCalls;

        if (toolChoice instanceof ToolChoice.Auto) {
            ToolChoiceAuto.Builder tcBuilder = ToolChoiceAuto.builder();
            if (parallelToolCalls != null) {
                tcBuilder.disableParallelToolUse(disableParallel);
            }
            builder.toolChoice(ofAuto(tcBuilder.build()));
        } else if (toolChoice instanceof ToolChoice.None) {
            // ToolChoiceNone does not support disable_parallel_tool_use
            if (parallelToolCalls != null && disableParallel) {
                log.debug(
                        "disable_parallel_tool_use is not supported with ToolChoice.None,"
                                + " ignoring");
            }
            builder.toolChoice(ofNone(ToolChoiceNone.builder().build()));
        } else if (toolChoice instanceof ToolChoice.Required) {
            // Anthropic doesn't have a direct "required" option, use "any" which forces tool
            // use
            log.warn(
                    "Anthropic API doesn't support ToolChoice.Required directly, using 'any'"
                            + " instead");
            ToolChoiceAny.Builder tcBuilder = ToolChoiceAny.builder();
            if (parallelToolCalls != null) {
                tcBuilder.disableParallelToolUse(disableParallel);
            }
            builder.toolChoice(ofAny(tcBuilder.build()));
        } else if (toolChoice instanceof ToolChoice.Specific specific) {
            ToolChoiceTool.Builder tcBuilder = ToolChoiceTool.builder().name(specific.toolName());
            if (parallelToolCalls != null) {
                tcBuilder.disableParallelToolUse(disableParallel);
            }
            builder.toolChoice(ofTool(tcBuilder.build()));
        } else {
            log.warn("Unknown tool choice type: {}", toolChoice);
        }
    }

    /**
     * Apply generation options to the builder.
     *
     * @param builder The message create params builder
     * @param options Generate options
     * @param defaultOptions Default generate options
     */
    public static void applyOptions(
            MessageCreateParams.Builder builder,
            GenerateOptions options,
            GenerateOptions defaultOptions) {
        Integer maxTokens = getOption(options, defaultOptions, GenerateOptions::getMaxTokens);
        if (maxTokens != null) {
            builder.maxTokens(maxTokens);
        }

        applyThinking(builder, options, defaultOptions);
        String defaultVersion = applyAdditionalHeaders(builder, defaultOptions);
        String requestVersion = applyAdditionalHeaders(builder, options);
        String apiVersion = requestVersion != null ? requestVersion : defaultVersion;
        if (apiVersion != null) {
            builder.replaceAdditionalHeaders(API_VERSION_HEADER, apiVersion);
        }

        Map<String, Object> sampling = new LinkedHashMap<>();
        applyBodyOptions(builder, defaultOptions, sampling);
        applyBodyOptions(builder, options, sampling);
        if (!sampling.isEmpty() && isDefaultProtocol(apiVersion)) {
            throw new IllegalArgumentException(
                    "Anthropic API "
                            + DEFAULT_API_VERSION
                            + " does not accept "
                            + String.join(", ", sampling.keySet())
                            + ". Remove these fields or set anthropic-version to 2023-06-01.");
        }
        sampling.forEach(
                (key, value) -> builder.putAdditionalBodyProperty(key, AnthropicJson.from(value)));

        applyAdditionalQueryParams(builder, defaultOptions);
        applyAdditionalQueryParams(builder, options);
    }

    private static String applyAdditionalHeaders(
            MessageCreateParams.Builder builder, GenerateOptions opts) {
        if (opts == null) return null;
        String apiVersion = null;
        Map<String, String> headers = opts.getAdditionalHeaders();
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                if (API_VERSION_HEADER.equalsIgnoreCase(entry.getKey())) {
                    String version = normalizeApiVersion(entry.getValue());
                    if (apiVersion != null && !apiVersion.equals(version)) {
                        throw new IllegalArgumentException("Conflicting anthropic-version headers");
                    }
                    apiVersion = version;
                } else {
                    builder.putAdditionalHeader(entry.getKey(), entry.getValue());
                }
            }
        }
        return apiVersion;
    }

    private static void applyBodyOptions(
            MessageCreateParams.Builder builder,
            GenerateOptions opts,
            Map<String, Object> sampling) {
        if (opts == null) return;
        putSamplingOption(sampling, "temperature", opts.getTemperature());
        putSamplingOption(sampling, "top_p", opts.getTopP());
        putSamplingOption(sampling, "top_k", opts.getTopK());
        Map<String, Object> params = opts.getAdditionalBodyParams();
        if (params != null) {
            for (Map.Entry<String, Object> entry : params.entrySet()) {
                if ("thinking".equals(entry.getKey())) continue;
                if (SAMPLING_FIELDS.contains(entry.getKey())) {
                    sampling.put(entry.getKey(), entry.getValue());
                } else {
                    builder.putAdditionalBodyProperty(
                            entry.getKey(), AnthropicJson.from(entry.getValue()));
                }
            }
        }
    }

    private static void applyThinking(
            MessageCreateParams.Builder builder,
            GenerateOptions options,
            GenerateOptions defaultOptions) {
        GenerateOptions source = resolveThinkingOptions(options, defaultOptions);
        if (source == null) {
            return;
        }

        Integer thinkingBudget = source.getThinkingBudget();
        Map<String, Object> bodyParams = source.getAdditionalBodyParams();
        boolean hasExplicitThinking = bodyParams != null && bodyParams.containsKey("thinking");
        if (thinkingBudget != null && hasExplicitThinking) {
            throw new IllegalArgumentException(
                    "Configure Anthropic thinking with either thinkingBudget or the explicit"
                            + " thinking body parameter, not both");
        }

        if (thinkingBudget != null) {
            if (thinkingBudget < 1024) {
                throw new IllegalArgumentException(
                        "Anthropic thinkingBudget must be at least 1024 tokens");
            }
            builder.enabledThinking(thinkingBudget);
            return;
        }

        Object thinking = bodyParams.get("thinking");
        if (thinking == null) {
            throw new IllegalArgumentException(
                    "Anthropic thinking body parameter must not be null");
        }
        builder.putAdditionalBodyProperty("thinking", AnthropicJson.from(thinking));
    }

    private static GenerateOptions resolveThinkingOptions(
            GenerateOptions options, GenerateOptions defaultOptions) {
        return hasThinkingConfiguration(options)
                ? options
                : hasThinkingConfiguration(defaultOptions) ? defaultOptions : null;
    }

    private static boolean isManualThinking(GenerateOptions source) {
        if (source == null) {
            return false;
        }
        if (source.getThinkingBudget() != null) {
            return true;
        }
        return "enabled"
                .equals(
                        ObjectMappers.jsonMapper()
                                .valueToTree(source.getAdditionalBodyParams().get("thinking"))
                                .path("type")
                                .asText());
    }

    private static boolean hasThinkingConfiguration(GenerateOptions options) {
        if (options == null) {
            return false;
        }
        Map<String, Object> bodyParams = options.getAdditionalBodyParams();
        return options.getThinkingBudget() != null
                || (bodyParams != null && bodyParams.containsKey("thinking"));
    }

    private static void putSamplingOption(Map<String, Object> sampling, String name, Number value) {
        if (value != null) {
            sampling.put(name, value);
        }
    }

    private static boolean isDefaultProtocol(String apiVersion) {
        return apiVersion == null || DEFAULT_API_VERSION.equals(apiVersion);
    }

    private static String normalizeApiVersion(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("anthropic-version must not be blank");
        }
        if (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("anthropic-version must not contain line breaks");
        }
        return value.strip();
    }

    public static int countNonMessageCacheMarkers(MessageCreateParams params) {
        JsonValue additionalCacheControl = params._additionalBodyProperties().get("cache_control");
        boolean additionalMarker =
                additionalCacheControl instanceof JsonObject object
                        && object.values().get("type") instanceof JsonString type
                        && "ephemeral".equals(type.value());
        int requestMarker = params.cacheControl().isPresent() || additionalMarker ? 1 : 0;
        return requestMarker
                + countSystemCacheMarkers(params)
                + (int)
                        params.tools().stream()
                                .flatMap(List::stream)
                                .filter(tool -> tool.cacheControl().isPresent())
                                .count();
    }

    private static int countSystemCacheMarkers(MessageCreateParams params) {
        return (int)
                params.system().stream()
                        .filter(MessageCreateParams.System::isTextBlockParams)
                        .flatMap(system -> system.asTextBlockParams().stream())
                        .filter(block -> block.cacheControl().isPresent())
                        .count();
    }

    public static MessageCreateParams applyCacheControlBudget(
            MessageCreateParams prefix,
            List<MessageParam> messages,
            AnthropicBaseFormatter formatter) {
        MessageCreateParams.Builder request = prefix.toBuilder().messages(messages);
        int overflow =
                countNonMessageCacheMarkers(prefix)
                        + AnthropicBaseFormatter.countCacheMarkers(messages)
                        - AnthropicBaseFormatter.MAX_CACHE_MARKERS;
        if (overflow <= 0) {
            return request.build();
        }

        CacheControlEphemeral automatic = formatter.automaticPrefixCacheControl();
        overflow -= removeAutomaticSystemMarkers(prefix, request, automatic, overflow);
        if (overflow > 0) {
            overflow -= removeAutomaticToolMarkers(prefix, request, automatic, overflow);
        }
        if (overflow > 0) {
            log.warn(
                    "Anthropic request contains {} supplied cache_control markers; provider limit"
                            + " is {}. Sending supplied markers unchanged.",
                    AnthropicBaseFormatter.MAX_CACHE_MARKERS + overflow,
                    AnthropicBaseFormatter.MAX_CACHE_MARKERS);
        }
        return request.build();
    }

    private static int removeAutomaticSystemMarkers(
            MessageCreateParams prefix,
            MessageCreateParams.Builder request,
            CacheControlEphemeral automatic,
            int overflow) {
        List<TextBlockParam> blocks =
                prefix.system()
                        .filter(MessageCreateParams.System::isTextBlockParams)
                        .map(MessageCreateParams.System::asTextBlockParams)
                        .orElse(List.of());
        List<TextBlockParam> updated = new ArrayList<>(blocks);
        int removed = 0;
        for (int i = blocks.size() - 1; i >= 0 && removed < overflow; i--) {
            TextBlockParam block = blocks.get(i);
            if (block.cacheControl().orElse(null) == automatic) {
                updated.set(i, block.toBuilder().cacheControl(JsonMissing.of()).build());
                removed++;
            }
        }
        if (removed > 0) {
            if (updated.size() == 1
                    && updated.get(0)
                            .equals(TextBlockParam.builder().text(updated.get(0).text()).build())) {
                request.system(updated.get(0).text());
            } else {
                request.systemOfTextBlockParams(updated);
            }
        }
        return removed;
    }

    private static int removeAutomaticToolMarkers(
            MessageCreateParams prefix,
            MessageCreateParams.Builder request,
            CacheControlEphemeral automatic,
            int overflow) {
        List<ToolUnion> tools = new ArrayList<>(prefix.tools().orElse(List.of()));
        int removed = 0;
        for (int i = tools.size() - 1; i >= 0 && removed < overflow; i--) {
            ToolUnion tool = tools.get(i);
            if (tool.isTool() && tool.asTool().cacheControl().orElse(null) == automatic) {
                tools.set(
                        i,
                        ToolUnion.ofTool(
                                tool.asTool().toBuilder().cacheControl(JsonMissing.of()).build()));
                removed++;
            }
        }
        if (removed > 0) {
            request.tools(tools);
        }
        return removed;
    }

    /** Validate message content restrictions for the current Messages API before sending. */
    public static void validateMessageHistory(MessageCreateParams params) {
        List<String> versions = params._additionalHeaders().values(API_VERSION_HEADER);
        if (!isDefaultProtocol(versions.isEmpty() ? null : normalizeApiVersion(versions.get(0)))) {
            return;
        }

        List<MessageParam> messages = params.messages();
        for (int index = 0; index < messages.size(); index++) {
            MessageParam message = messages.get(index);
            if ((!message.isUser() && !message.isAssistant())
                    || !message.content().isContentBlockParams()) {
                continue;
            }
            for (ContentBlockParam block : message.content().asContentBlockParams()) {
                if (message.isAssistant() && block.isDocument()) {
                    throw new IllegalArgumentException(
                            "Anthropic API "
                                    + DEFAULT_API_VERSION
                                    + " does not allow a document directly in assistant message "
                                    + index
                                    + ". Send the document in a user message.");
                }
                if (message.isUser() && hasUserCitations(block)) {
                    throw new IllegalArgumentException(
                            "Anthropic API "
                                    + DEFAULT_API_VERSION
                                    + " does not allow non-empty citations on text in user message "
                                    + index
                                    + ". Remove the text citations.");
                }
            }
        }
    }

    private static boolean hasUserCitations(ContentBlockParam block) {
        if (block.isText()) {
            return hasCitations(block.asText());
        }
        if (block.isSearchResult()) {
            return hasCitations(block.asSearchResult());
        }
        if (block.isDocument()) {
            return hasCitations(block.asDocument());
        }
        return block
                .toolResult()
                .flatMap(ToolResultBlockParam::content)
                .flatMap(ToolResultBlockParam.Content::blocks)
                .stream()
                .flatMap(List::stream)
                .anyMatch(
                        nested ->
                                nested.text().map(AnthropicToolsHelper::hasCitations).orElse(false)
                                        || nested.searchResult()
                                                .map(AnthropicToolsHelper::hasCitations)
                                                .orElse(false)
                                        || nested.document()
                                                .map(AnthropicToolsHelper::hasCitations)
                                                .orElse(false));
    }

    private static boolean hasCitations(DocumentBlockParam block) {
        return block.source().content().flatMap(source -> source.content().blockSource()).stream()
                .flatMap(List::stream)
                .map(ContentBlockSourceContent::text)
                .flatMap(Optional::stream)
                .anyMatch(AnthropicToolsHelper::hasCitations);
    }

    private static boolean hasCitations(SearchResultBlockParam block) {
        return block.content().stream().anyMatch(AnthropicToolsHelper::hasCitations);
    }

    private static boolean hasCitations(TextBlockParam block) {
        return block.citations().filter(citations -> !citations.isEmpty()).isPresent();
    }

    private static void applyAdditionalQueryParams(
            MessageCreateParams.Builder builder, GenerateOptions opts) {
        if (opts == null) return;
        Map<String, String> params = opts.getAdditionalQueryParams();
        if (params != null && !params.isEmpty()) {
            for (Map.Entry<String, String> entry : params.entrySet()) {
                builder.putAdditionalQueryParam(entry.getKey(), entry.getValue());
            }
            log.debug("Applied {} additional query params to Anthropic request", params.size());
        }
    }

    /**
     * Get option value, preferring specific over default.
     */
    private static <T> T getOption(
            GenerateOptions options,
            GenerateOptions defaultOptions,
            Function<GenerateOptions, T> getter) {
        if (options != null) {
            T value = getter.apply(options);
            if (value != null) {
                return value;
            }
        }
        if (defaultOptions != null) {
            return getter.apply(defaultOptions);
        }
        return null;
    }
}
