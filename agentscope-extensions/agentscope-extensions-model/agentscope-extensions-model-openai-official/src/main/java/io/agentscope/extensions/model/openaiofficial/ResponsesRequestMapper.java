/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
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
package io.agentscope.extensions.model.openaiofficial;

import com.openai.core.JsonField;
import com.openai.core.JsonMissing;
import com.openai.core.JsonValue;
import com.openai.models.Reasoning;
import com.openai.models.ReasoningEffort;
import com.openai.models.ResponseFormatJsonObject;
import com.openai.models.ResponsesModel;
import com.openai.models.responses.EasyInputMessage;
import com.openai.models.responses.FunctionTool;
import com.openai.models.responses.ResponseCreateParams;
import com.openai.models.responses.ResponseFormatTextJsonSchemaConfig;
import com.openai.models.responses.ResponseFunctionCallOutputItem;
import com.openai.models.responses.ResponseFunctionToolCall;
import com.openai.models.responses.ResponseInputContent;
import com.openai.models.responses.ResponseInputFile;
import com.openai.models.responses.ResponseInputImage;
import com.openai.models.responses.ResponseInputImageContent;
import com.openai.models.responses.ResponseInputItem;
import com.openai.models.responses.ResponseInputText;
import com.openai.models.responses.ResponseInputTextContent;
import com.openai.models.responses.ResponseReasoningItem;
import com.openai.models.responses.ResponseTextConfig;
import com.openai.models.responses.ResponseToolSearchOutputItemParam;
import com.openai.models.responses.Tool;
import com.openai.models.responses.ToolChoiceFunction;
import com.openai.models.responses.ToolChoiceOptions;
import io.agentscope.core.formatter.DocumentReferenceRenderer;
import io.agentscope.core.formatter.JsonSchema;
import io.agentscope.core.formatter.MediaUtils;
import io.agentscope.core.formatter.ResponseFormat;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.FileIdSource;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.Source;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.PromptCacheConfig;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.tool.search.ToolSearchTool;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.model.openaiofficial.tool.OpenAIServerTool;
import io.agentscope.extensions.model.openaiofficial.tool.ResponsesServerToolHelper;
import io.agentscope.extensions.model.openaiofficial.tool.ResponsesToolHelper;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Maps AgentScope inputs to OpenAI Responses API {@link ResponseCreateParams}.
 *
 * <p>Handles options mapping, message history mapping (including reasoning replay),
 * tool definition mapping, and all fail-fast validation for unsupported fields.
 */
final class ResponsesRequestMapper {

    // Keep inline documents consistent with MediaUtils.fileToBase64's existing limit.
    private static final long MAX_DOCUMENT_SIZE_BYTES = 50L * 1024 * 1024;

    static final ResponseInputText.PromptCacheBreakpoint EXPLICIT_TEXT_BREAKPOINT =
            ResponseInputText.PromptCacheBreakpoint.builder()
                    .mode(JsonValue.from("explicit"))
                    .build();
    static final ResponseInputImage.PromptCacheBreakpoint EXPLICIT_IMAGE_BREAKPOINT =
            ResponseInputImage.PromptCacheBreakpoint.builder()
                    .mode(JsonValue.from("explicit"))
                    .build();
    static final ResponseInputFile.PromptCacheBreakpoint EXPLICIT_FILE_BREAKPOINT =
            ResponseInputFile.PromptCacheBreakpoint.builder()
                    .mode(JsonValue.from("explicit"))
                    .build();

    private ResponsesRequestMapper() {}

    /**
     * Maps AgentScope messages, tools, and options to a {@link ResponseCreateParams}.
     *
     * @param messages         the conversation history
     * @param tools            local function tool definitions
     * @param serverTools      provider-executed built-in tools
     * @param effectiveOptions the merged (per-call + configured) generation options
     * @param strictTools      the model-level strict tools setting (null = not set)
     * @param strictJsonSchema the model-level strict JSON schema setting (null = not set)
     * @param historyMapper function that converts messages to Responses API input items;
     *     use {@link #mapHistory(List)} for default 1:1 mapping, or pass a
     *     {@link ResponsesMultiAgentFormatter#formatHistory} method reference for
     *     multi-agent conversation merging
     * @return a built {@link ResponseCreateParams}
     */
    static ResponseCreateParams map(
            List<Msg> messages,
            List<ToolSchema> tools,
            List<OpenAIServerTool> serverTools,
            GenerateOptions effectiveOptions,
            Boolean strictTools,
            Boolean strictJsonSchema,
            Function<List<Msg>, List<ResponseInputItem>> historyMapper) {

        validateRejectedFields(effectiveOptions);

        Map<String, Object> additionalBodyParams = effectiveOptions.getAdditionalBodyParams();
        if (additionalBodyParams != null && !additionalBodyParams.isEmpty()) {
            validateWhitelist(additionalBodyParams);
        }

        ResponseCreateParams.Builder builder =
                ResponseCreateParams.builder()
                        .store(false)
                        .model(ResponsesModel.ofString(effectiveOptions.getModelName()));

        mapOptions(builder, effectiveOptions, strictJsonSchema);

        if (additionalBodyParams != null && !additionalBodyParams.isEmpty()) {
            mapAdditionalBodyParams(builder, additionalBodyParams);
        }

        builder.inputOfResponse(
                applyToolSearchStrictDefaults(historyMapper.apply(messages), strictTools));

        boolean hasToolSearchServerTool =
                serverTools != null
                        && serverTools.stream()
                                .anyMatch(
                                        serverTool ->
                                                OpenAIServerTool.TOOL_SEARCH.equals(
                                                        serverTool.getType()));
        if (hasToolSearchServerTool
                && tools != null
                && tools.stream().anyMatch(ToolSchema::isToolSearch)) {
            throw new OpenAIOfficialModelException(
                    "Hosted and client-executed tool search cannot be combined");
        }
        List<Tool> mappedTools =
                tools != null && !tools.isEmpty()
                        ? mapTools(tools, strictTools, hasToolSearchServerTool)
                        : List.of();
        List<Tool> mergedTools = ResponsesServerToolHelper.mergeTools(mappedTools, serverTools);
        if (!mergedTools.isEmpty()) {
            builder.tools(mergedTools);
        }
        ResponsesServerToolHelper.applyIncludes(builder, serverTools);

        if (effectiveOptions.getToolChoice() != null) {
            mapToolChoice(builder, effectiveOptions.getToolChoice());
        }

        return builder.build();
    }

    private static List<ResponseInputItem> applyToolSearchStrictDefaults(
            List<ResponseInputItem> items, Boolean strictTools) {
        return items.stream()
                .map(
                        item -> {
                            if (!item.isToolSearchOutput()
                                    || item.asToolSearchOutput()
                                            .execution()
                                            .filter(
                                                    ResponseToolSearchOutputItemParam.Execution
                                                                    .CLIENT
                                                            ::equals)
                                            .isEmpty()) return item;
                            var output = item.asToolSearchOutput();
                            List<Tool> tools =
                                    output.tools().stream()
                                            .map(
                                                    tool -> {
                                                        if (!tool.isFunction()
                                                                || tool.asFunction()
                                                                        .strict()
                                                                        .isPresent()) return tool;
                                                        return Tool.ofFunction(
                                                                tool.asFunction().toBuilder()
                                                                        .strict(
                                                                                Boolean.TRUE.equals(
                                                                                        strictTools))
                                                                        .build());
                                                    })
                                            .toList();
                            return ResponseInputItem.ofToolSearchOutput(
                                    output.toBuilder().tools(tools).build());
                        })
                .toList();
    }

    // ── Options mapping ──────────────────────────────────────────

    private static void mapOptions(
            ResponseCreateParams.Builder builder,
            GenerateOptions options,
            Boolean strictJsonSchema) {

        if (options.getTemperature() != null) {
            builder.temperature(options.getTemperature());
        }
        if (options.getTopP() != null) {
            builder.topP(options.getTopP());
        }

        Integer maxTokens = options.getMaxCompletionTokens();
        if (maxTokens == null) {
            maxTokens = options.getMaxTokens();
        }
        if (maxTokens != null) {
            builder.maxOutputTokens(maxTokens.longValue());
        }

        if (options.getParallelToolCalls() != null) {
            builder.parallelToolCalls(options.getParallelToolCalls());
        }

        PromptCacheConfig promptCache = options.getPromptCache();
        if (promptCache != null && !promptCache.isEmpty()) {
            ResponseCreateParams.PromptCacheOptions.Builder pco =
                    ResponseCreateParams.PromptCacheOptions.builder();
            // Responses API defaults prompt_cache_options.mode to "implicit" (auto-cache);
            // emit "explicit" whenever autoCache is not true so TTL-only or manualOnly never
            // triggers automatic caching unexpectedly.
            pco.mode(
                    Boolean.TRUE.equals(promptCache.getAutoCache())
                            ? ResponseCreateParams.PromptCacheOptions.Mode.IMPLICIT
                            : ResponseCreateParams.PromptCacheOptions.Mode.EXPLICIT);
            if (promptCache.getTtl() != null) {
                pco.ttl(
                        ResponseCreateParams.PromptCacheOptions.Ttl.of(
                                promptCache.getTtl().getValue()));
            }
            builder.promptCacheOptions(pco.build());
        }

        if (options.getReasoningEffort() != null
                || hasWhitelistKey(options, "reasoning.summary")
                || hasWhitelistKey(options, "reasoning.context")
                || hasWhitelistKey(options, "reasoning.mode")) {
            builder.reasoning(buildReasoning(options));
        }

        if (options.getResponseFormat() != null) {
            ResponseFormat format = options.getResponseFormat();
            if (format.getType() != null) {
                switch (format.getType()) {
                    case "json_object" ->
                            builder.text(
                                    ResponseTextConfig.builder()
                                            .format(ResponseFormatJsonObject.builder().build())
                                            .build());
                    case "json_schema" -> {
                        JsonSchema schema = format.getJsonSchema();
                        if (schema == null || schema.getName() == null) {
                            throw new OpenAIOfficialModelException(
                                    "json_schema response format requires a non-null"
                                            + " schema or schema name.");
                        }
                        ResponseFormatTextJsonSchemaConfig.Builder schemaBuilder =
                                ResponseFormatTextJsonSchemaConfig.builder()
                                        .name(schema.getName())
                                        .schema(buildSchema(schema.getSchema()));
                        if (schema.getDescription() != null) {
                            schemaBuilder.description(schema.getDescription());
                        }
                        Boolean effectiveStrict =
                                schema.getStrict() != null ? schema.getStrict() : strictJsonSchema;
                        if (effectiveStrict != null) {
                            schemaBuilder.strict(effectiveStrict);
                        }
                        builder.text(
                                ResponseTextConfig.builder().format(schemaBuilder.build()).build());
                    }
                    case "text" -> {
                        // SDK default is plain text; no need to set text param
                    }
                    default ->
                            throw new OpenAIOfficialModelException(
                                    "Unsupported response format type: " + format.getType());
                }
            }
        }
    }

    private static boolean hasWhitelistKey(GenerateOptions options, String key) {
        Map<String, Object> params = options.getAdditionalBodyParams();
        return params != null && params.get(key) != null;
    }

    private static Reasoning buildReasoning(GenerateOptions options) {
        Reasoning.Builder builder = Reasoning.builder();
        if (options.getReasoningEffort() != null) {
            // validate() forces client-side enum checking; of() alone accepts any string
            builder.effort(ReasoningEffort.of(options.getReasoningEffort()).validate());
        }
        Map<String, Object> params = options.getAdditionalBodyParams();
        if (params != null) {
            String summary = asString(params.get("reasoning.summary"));
            if (summary != null) {
                builder.summary(Reasoning.Summary.of(summary).validate());
            }
            String context = asString(params.get("reasoning.context"));
            if (context != null) {
                builder.context(Reasoning.Context.of(context).validate());
            }
            String mode = asString(params.get("reasoning.mode"));
            if (mode != null) {
                builder.mode(Reasoning.Mode.of(mode).validate());
            }
        }
        return builder.build();
    }

    // ── AdditionalBodyParams mapping ─────────────────────────────

    private static void validateWhitelist(Map<String, Object> params) {
        for (String key : params.keySet()) {
            if (!OpenAIOfficialConstants.ADDITIONAL_BODY_PARAMS_WHITELIST.contains(key)) {
                throw new OpenAIOfficialModelException(
                        "additionalBodyParams key '"
                                + key
                                + "' is not in the whitelist for the openai-official"
                                + " provider.");
            }
        }
    }

    private static void mapAdditionalBodyParams(
            ResponseCreateParams.Builder builder, Map<String, Object> params) {

        String store = asString(params.get("store"));
        if (store != null) {
            if (!store.equalsIgnoreCase("true") && !store.equalsIgnoreCase("false")) {
                throw new OpenAIOfficialModelException(
                        "Invalid store value '" + store + "': expected a boolean.");
            }
            builder.store(Boolean.parseBoolean(store));
        }

        String previousResponseId = asString(params.get("previous_response_id"));
        if (previousResponseId != null) {
            builder.previousResponseId(previousResponseId);
        }

        String maxToolCalls = asString(params.get("max_tool_calls"));
        if (maxToolCalls != null) {
            try {
                builder.maxToolCalls(Long.parseLong(maxToolCalls));
            } catch (NumberFormatException e) {
                throw new OpenAIOfficialModelException(
                        "Invalid max_tool_calls value '"
                                + maxToolCalls
                                + "': expected a long integer.");
            }
        }

        String serviceTier = asString(params.get("service_tier"));
        if (serviceTier != null) {
            builder.serviceTier(ResponseCreateParams.ServiceTier.of(serviceTier).validate());
        }

        String promptCacheKey = asString(params.get("prompt_cache_key"));
        if (promptCacheKey != null) {
            builder.promptCacheKey(promptCacheKey);
        }

        Object promptCacheOptionsRaw = params.get("prompt_cache_options");
        if (promptCacheOptionsRaw != null) {
            if (!(promptCacheOptionsRaw instanceof Map<?, ?>)) {
                throw new OpenAIOfficialModelException(
                        "prompt_cache_options must be a Map, got: "
                                + promptCacheOptionsRaw.getClass().getSimpleName());
            }
            builder.promptCacheOptions(buildPromptCacheOptions((Map<?, ?>) promptCacheOptionsRaw));
        }

        String safetyIdentifier = asString(params.get("safety_identifier"));
        if (safetyIdentifier != null) {
            builder.safetyIdentifier(safetyIdentifier);
        }
    }

    private static ResponseCreateParams.PromptCacheOptions buildPromptCacheOptions(Map<?, ?> raw) {
        ResponseCreateParams.PromptCacheOptions.Builder builder =
                ResponseCreateParams.PromptCacheOptions.builder();
        String mode = asString(raw.get("mode"));
        if (mode != null) {
            builder.mode(ResponseCreateParams.PromptCacheOptions.Mode.of(mode).validate());
        }
        String ttl = asString(raw.get("ttl"));
        if (ttl != null) {
            String trimmedTtl = ttl.strip();
            if (trimmedTtl.isEmpty()) {
                throw new OpenAIOfficialModelException(
                        "prompt_cache_options.ttl must not be blank.");
            }
            var sdkTtl = ResponseCreateParams.PromptCacheOptions.Ttl.of(trimmedTtl);
            // OpenAI Java SDK 的枚举未声明百炼使用的两个 TTL。
            builder.ttl(
                    "5m".equals(trimmedTtl) || "1h".equals(trimmedTtl)
                            ? sdkTtl
                            : sdkTtl.validate());
        }
        return builder.build();
    }

    // ── Rejected fields validation ───────────────────────────────

    private static void validateRejectedFields(GenerateOptions options) {
        if (options.getEndpointPath() != null && !options.getEndpointPath().isBlank()) {
            throw new OpenAIOfficialModelException(
                    "endpointPath is not supported by the openai-official provider.");
        }
        if (options.getFrequencyPenalty() != null) {
            throw new OpenAIOfficialModelException(
                    "frequencyPenalty is not supported by the openai-official provider.");
        }
        if (options.getPresencePenalty() != null) {
            throw new OpenAIOfficialModelException(
                    "presencePenalty is not supported by the openai-official provider.");
        }
        if (options.getTopK() != null) {
            throw new OpenAIOfficialModelException(
                    "topK is not supported by the openai-official provider.");
        }
        if (options.getSeed() != null) {
            throw new OpenAIOfficialModelException(
                    "seed is not supported by the openai-official provider.");
        }
        if (options.getCacheControl() != null) {
            throw new OpenAIOfficialModelException(
                    "cacheControl is not supported by the openai-official provider.");
        }
        if (options.getThinkingBudget() != null) {
            throw new OpenAIOfficialModelException(
                    "thinkingBudget is not supported by the openai-official provider.");
        }
        if (options.getAdditionalHeaders() != null && !options.getAdditionalHeaders().isEmpty()) {
            throw new OpenAIOfficialModelException(
                    "per-request additionalHeaders are not supported by the"
                            + " openai-official provider. Use builder-level"
                            + " additionalHeaders instead.");
        }
        if (options.getAdditionalQueryParams() != null
                && !options.getAdditionalQueryParams().isEmpty()) {
            throw new OpenAIOfficialModelException(
                    "per-request additionalQueryParams are not supported by"
                            + " the openai-official provider.");
        }
    }

    // ── History mapping ──────────────────────────────────────────

    static List<ResponseInputItem> mapHistory(List<Msg> messages) {
        List<ResponseInputItem> items = new ArrayList<>();
        for (Msg msg : messages) {
            mapMessage(msg, items);
        }
        return items;
    }

    static void mapMessage(Msg msg, List<ResponseInputItem> items) {
        switch (msg.getRole()) {
            case SYSTEM -> mapSystemMessage(msg, items);
            case USER -> mapUserMessage(msg, items);
            case ASSISTANT -> mapAssistantMessage(msg, items);
            case TOOL -> mapToolMessage(msg, items);
        }
    }

    static void mapSystemMessage(Msg msg, List<ResponseInputItem> items) {
        // Msg.validateRoleContent only allows TextBlock for the SYSTEM role during construction
        Set<Integer> breakpointBlocks = resolveBreakpointBlocks(msg);
        boolean markEnd = hasMessageCacheBreakpoint(msg);
        if (!markEnd && breakpointBlocks.isEmpty()) {
            String text = collectText(msg);
            items.add(
                    ResponseInputItem.ofEasyInputMessage(
                            EasyInputMessage.builder()
                                    .role(EasyInputMessage.Role.SYSTEM)
                                    .content(text != null ? text : "")
                                    .build()));
            return;
        }
        List<ResponseInputContent> parts = new ArrayList<>();
        if (!breakpointBlocks.isEmpty() && msg.getContent() != null) {
            List<?> blocks = msg.getContent();
            for (int i = 0; i < blocks.size(); i++) {
                if (blocks.get(i) instanceof TextBlock tb) {
                    ResponseInputText.Builder textBuilder =
                            ResponseInputText.builder().text(tb.getText());
                    if (breakpointBlocks.contains(i)) {
                        textBuilder.promptCacheBreakpoint(EXPLICIT_TEXT_BREAKPOINT);
                    }
                    parts.add(ResponseInputContent.ofInputText(textBuilder.build()));
                }
            }
        } else {
            String text = collectText(msg);
            parts.add(
                    ResponseInputContent.ofInputText(
                            ResponseInputText.builder()
                                    .text(text != null ? text : "")
                                    .promptCacheBreakpoint(EXPLICIT_TEXT_BREAKPOINT)
                                    .build()));
        }
        if (markEnd && !parts.isEmpty()) {
            int lastIdx = parts.size() - 1;
            parts.set(lastIdx, withExplicitBreakpoint(parts.get(lastIdx)));
        }
        EasyInputMessage.Builder msgBuilder =
                EasyInputMessage.builder().role(EasyInputMessage.Role.SYSTEM);
        if (!parts.isEmpty()) {
            msgBuilder.contentOfResponseInputMessageContentList(parts);
        } else {
            msgBuilder.content("");
        }
        items.add(ResponseInputItem.ofEasyInputMessage(msgBuilder.build()));
    }

    static void mapUserMessage(Msg msg, List<ResponseInputItem> items) {
        List<?> blocks = msg.getContent();
        Set<Integer> breakpointBlocks = resolveBreakpointBlocks(msg);
        boolean markEnd = hasMessageCacheBreakpoint(msg);
        if (blocks == null || blocks.isEmpty()) {
            if (markEnd) {
                items.add(
                        ResponseInputItem.ofEasyInputMessage(
                                EasyInputMessage.builder()
                                        .role(EasyInputMessage.Role.USER)
                                        .contentOfResponseInputMessageContentList(
                                                List.of(
                                                        ResponseInputContent.ofInputText(
                                                                ResponseInputText.builder()
                                                                        .text("")
                                                                        .promptCacheBreakpoint(
                                                                                EXPLICIT_TEXT_BREAKPOINT)
                                                                        .build())))
                                        .build()));
            } else {
                items.add(
                        ResponseInputItem.ofEasyInputMessage(
                                EasyInputMessage.builder()
                                        .role(EasyInputMessage.Role.USER)
                                        .content("")
                                        .build()));
            }
            return;
        }

        if (!markEnd
                && breakpointBlocks.isEmpty()
                && blocks.size() == 1
                && blocks.get(0) instanceof TextBlock tb) {
            items.add(
                    ResponseInputItem.ofEasyInputMessage(
                            EasyInputMessage.builder()
                                    .role(EasyInputMessage.Role.USER)
                                    .content(tb.getText())
                                    .build()));
            return;
        }

        List<ResponseInputContent> parts = new ArrayList<>();
        for (int i = 0; i < blocks.size(); i++) {
            Object block = blocks.get(i);
            ResponseInputContent part;
            if (block instanceof TextBlock tb) {
                part =
                        ResponseInputContent.ofInputText(
                                ResponseInputText.builder().text(tb.getText()).build());
            } else if (block instanceof ImageBlock ib) {
                String imageUrl = resolveImageUrl(ib.getSource());
                part =
                        ResponseInputContent.ofInputImage(
                                ResponseInputImage.builder()
                                        .imageUrl(imageUrl)
                                        .detail(ResponseInputImage.Detail.of("auto"))
                                        .build());
            } else if (block instanceof DocumentBlock document) {
                part = ResponseInputContent.ofInputFile(mapDocument(document));
            } else if (block instanceof DataBlock db) {
                String imageUrl = resolveDataBlockImageUrl(db);
                part =
                        ResponseInputContent.ofInputImage(
                                ResponseInputImage.builder()
                                        .imageUrl(imageUrl)
                                        .detail(ResponseInputImage.Detail.of("auto"))
                                        .build());
            } else {
                throw new OpenAIOfficialModelException(
                        "Unsupported content block in user message: "
                                + block.getClass().getSimpleName());
            }
            if (breakpointBlocks.contains(i)) {
                part = withExplicitBreakpoint(part);
            }
            parts.add(part);
        }
        if (markEnd && !parts.isEmpty()) {
            int lastIdx = parts.size() - 1;
            parts.set(lastIdx, withExplicitBreakpoint(parts.get(lastIdx)));
        }
        items.add(
                ResponseInputItem.ofEasyInputMessage(
                        EasyInputMessage.builder()
                                .role(EasyInputMessage.Role.USER)
                                .contentOfResponseInputMessageContentList(parts)
                                .build()));
    }

    static void mapAssistantMessage(Msg msg, List<ResponseInputItem> items) {
        String encryptedContent = null;
        ThinkingBlock thinkingBlock = msg.getFirstContentBlock(ThinkingBlock.class);
        if (thinkingBlock != null && thinkingBlock.getMetadata() != null) {
            Object ec =
                    thinkingBlock
                            .getMetadata()
                            .get(OpenAIOfficialConstants.MD_REASONING_ENCRYPTED_CONTENT);
            if (ec instanceof String s) {
                encryptedContent = s;
            }
        }

        if (encryptedContent != null) {
            mapReasoningReplay(msg, encryptedContent, items);
        }

        Set<Integer> breakpointBlocks = resolveBreakpointBlocks(msg);
        boolean markEnd = hasMessageCacheBreakpoint(msg);
        if (markEnd || !breakpointBlocks.isEmpty()) {
            List<ContentBlock> blocks = msg.getContent();
            for (int i = 0; i < blocks.size(); i++) {
                var block = blocks.get(i);
                if ((breakpointBlocks.contains(i)
                                && !(block instanceof TextBlock || block instanceof DocumentBlock))
                        || (markEnd
                                && (block instanceof ToolUseBlock
                                        || block instanceof ToolResultBlock))) {
                    throw unsupportedCacheBreakpoint(block.getClass().getSimpleName());
                }
            }
        }
        if (!markEnd && breakpointBlocks.isEmpty()) {
            String text = collectAssistantText(msg);
            if (text != null && !text.isEmpty()) {
                items.add(
                        ResponseInputItem.ofEasyInputMessage(
                                EasyInputMessage.builder()
                                        .role(EasyInputMessage.Role.ASSISTANT)
                                        .content(text)
                                        .build()));
            }
        } else {
            List<ResponseInputContent> parts = new ArrayList<>();
            List<?> assistantBlocks = msg.getContent();
            if (!breakpointBlocks.isEmpty() && assistantBlocks != null) {
                for (int i = 0; i < assistantBlocks.size(); i++) {
                    Object b = assistantBlocks.get(i);
                    ResponseInputText.Builder textBuilder = null;
                    if (b instanceof TextBlock tb) {
                        textBuilder = ResponseInputText.builder().text(tb.getText());
                    } else if (b instanceof DocumentBlock document) {
                        textBuilder =
                                ResponseInputText.builder()
                                        .text(DocumentReferenceRenderer.render(document));
                    }
                    if (textBuilder != null) {
                        if (breakpointBlocks.contains(i)) {
                            textBuilder.promptCacheBreakpoint(EXPLICIT_TEXT_BREAKPOINT);
                        }
                        parts.add(ResponseInputContent.ofInputText(textBuilder.build()));
                    }
                }
            } else {
                String text = collectAssistantText(msg);
                if (text != null && !text.isEmpty()) {
                    parts.add(
                            ResponseInputContent.ofInputText(
                                    ResponseInputText.builder()
                                            .text(text)
                                            .promptCacheBreakpoint(EXPLICIT_TEXT_BREAKPOINT)
                                            .build()));
                }
            }
            if (markEnd && !parts.isEmpty()) {
                int lastIdx = parts.size() - 1;
                parts.set(lastIdx, withExplicitBreakpoint(parts.get(lastIdx)));
            }
            if (!parts.isEmpty()) {
                items.add(
                        ResponseInputItem.ofEasyInputMessage(
                                EasyInputMessage.builder()
                                        .role(EasyInputMessage.Role.ASSISTANT)
                                        .contentOfResponseInputMessageContentList(parts)
                                        .build()));
            }
        }

        List<?> blocks = msg.getContent();
        if (blocks != null) {
            for (Object block : blocks) {
                if (block instanceof ToolUseBlock tb) {
                    mapToolUseBlock(tb, items);
                } else if (block instanceof ToolResultBlock trb && trb.isServerTool()) {
                    ResponsesServerToolHelper.restoreServerToolItem(trb.getMetadata())
                            .ifPresent(items::add);
                } else if (block instanceof ThinkingBlock) {
                    if (encryptedContent == null) {
                        throw new OpenAIOfficialModelException(
                                "Cannot map ThinkingBlock to a Responses reasoning"
                                        + " input item without encrypted_content.");
                    }
                } else if (block instanceof DocumentBlock) {
                    // Rendered by collectAssistantText; keep the block visible in history.
                } else if (!(block instanceof TextBlock)) {
                    throw new OpenAIOfficialModelException(
                            "Unsupported content block in assistant message: "
                                    + block.getClass().getSimpleName());
                }
            }
        }
    }

    static Set<Integer> resolveBreakpointBlocks(Msg msg) {
        if (msg == null || msg.getMetadata() == null) {
            return Set.of();
        }
        Object raw = msg.getMetadata().get(MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS);
        int size = msg.getContent() == null ? 0 : msg.getContent().size();
        if (raw instanceof Number num) {
            int index = num.intValue();
            return index >= 0 && index < size && num.doubleValue() == index
                    ? Set.of(index)
                    : Set.of();
        }
        if (raw instanceof Collection<?> values && !values.isEmpty()) {
            Set<Integer> indices = new LinkedHashSet<>();
            for (Object value : values) {
                if (value instanceof Number num) {
                    int index = num.intValue();
                    if (index >= 0 && index < size && num.doubleValue() == index) {
                        indices.add(index);
                    }
                }
            }
            return indices.isEmpty() ? Set.of() : indices;
        }
        return Set.of();
    }

    static boolean hasMessageCacheBreakpoint(Msg msg) {
        return msg != null
                && msg.getMetadata() != null
                && Boolean.TRUE.equals(msg.getMetadata().get(MessageMetadataKeys.CACHE_CONTROL));
    }

    static ResponseInputContent withExplicitBreakpoint(ResponseInputContent content) {
        if (content.isInputText()) {
            return ResponseInputContent.ofInputText(
                    content.asInputText().toBuilder()
                            .promptCacheBreakpoint(EXPLICIT_TEXT_BREAKPOINT)
                            .build());
        }
        if (content.isInputImage()) {
            return ResponseInputContent.ofInputImage(
                    content.asInputImage().toBuilder()
                            .promptCacheBreakpoint(EXPLICIT_IMAGE_BREAKPOINT)
                            .build());
        }
        if (content.isInputFile()) {
            return ResponseInputContent.ofInputFile(
                    content.asInputFile().toBuilder()
                            .promptCacheBreakpoint(EXPLICIT_FILE_BREAKPOINT)
                            .build());
        }
        return content;
    }

    private static void mapReasoningReplay(
            Msg msg, String encryptedContent, List<ResponseInputItem> items) {
        ResponseReasoningItem.Builder builder =
                ResponseReasoningItem.builder()
                        .id((JsonField) JsonMissing.of())
                        .encryptedContent(encryptedContent);

        ThinkingBlock thinkingBlock = msg.getFirstContentBlock(ThinkingBlock.class);
        String summary = thinkingBlock != null ? thinkingBlock.getThinking() : null;

        // SDK requires the summary field; set empty list when no summary text
        if (summary != null && !summary.isEmpty()) {
            builder.summary(List.of(ResponseReasoningItem.Summary.builder().text(summary).build()));
        } else {
            builder.summary(List.of());
        }
        items.add(ResponseInputItem.ofReasoning(builder.build()));
    }

    private static void mapToolUseBlock(ToolUseBlock tb, List<ResponseInputItem> items) {
        Objects.requireNonNull(tb.getId(), "ToolUseBlock.id must not be null for history replay");
        Objects.requireNonNull(
                tb.getName(), "ToolUseBlock.name must not be null for history replay");

        if (Boolean.TRUE.equals(
                tb.getMetadata().get(ResponsesToolHelper.CLIENT_TOOL_SEARCH_CALL_METADATA))) {
            items.add(ResponsesToolHelper.restoreClientToolSearch(tb));
            return;
        }
        if (tb.isServerTool()) {
            ResponsesServerToolHelper.restoreServerToolItem(tb.getMetadata()).ifPresent(items::add);
            return;
        }

        String arguments = JsonUtils.resolveToolCallArgsJson(tb);

        ResponseFunctionToolCall.Builder functionCall =
                ResponseFunctionToolCall.builder()
                        .callId(tb.getId())
                        .name(tb.getName())
                        .arguments(arguments);
        Object namespace = tb.getMetadata().get(OpenAIOfficialConstants.MD_FUNCTION_CALL_NAMESPACE);
        if (namespace instanceof String value && !value.isBlank()) {
            functionCall.namespace(value);
        }

        items.add(ResponseInputItem.ofFunctionCall(functionCall.build()));
    }

    private static OpenAIOfficialModelException unsupportedCacheBreakpoint(String blockType) {
        return new OpenAIOfficialModelException(
                "Responses prompt cache breakpoints require a message content item; cannot mark "
                        + blockType
                        + " in tool or reasoning history.");
    }

    static void mapToolMessage(Msg msg, List<ResponseInputItem> items) {
        if (hasMessageCacheBreakpoint(msg) || !resolveBreakpointBlocks(msg).isEmpty()) {
            throw unsupportedCacheBreakpoint("tool result");
        }
        List<?> blocks = msg.getContent();
        if (blocks == null || blocks.isEmpty()) {
            throw new OpenAIOfficialModelException(
                    "Tool message has no content blocks; at least one"
                            + " ToolResultBlock is required for history replay.");
        }
        for (Object block : blocks) {
            if (block instanceof ToolResultBlock trb) {
                mapToolResultBlock(trb, items);
            } else {
                throw new OpenAIOfficialModelException(
                        "Unsupported content block in tool message: "
                                + block.getClass().getSimpleName());
            }
        }
    }

    private static void mapToolResultBlock(ToolResultBlock trb, List<ResponseInputItem> items) {
        Objects.requireNonNull(
                trb.getId(), "ToolResultBlock.id must not be null for history replay");

        boolean clientSearch =
                items.stream()
                        .filter(ResponseInputItem::isToolSearchCall)
                        .map(ResponseInputItem::asToolSearchCall)
                        .anyMatch(
                                call ->
                                        call.callId().filter(trb.getId()::equals).isPresent()
                                                && call.execution()
                                                        .filter(
                                                                value ->
                                                                        "client"
                                                                                .equals(
                                                                                        value
                                                                                                .asString()))
                                                        .isPresent());
        if (clientSearch) {
            ResponseToolSearchOutputItemParam.Builder result =
                    ResponseToolSearchOutputItemParam.builder()
                            .callId(trb.getId())
                            .execution(ResponseToolSearchOutputItemParam.Execution.CLIENT)
                            .status(ResponseToolSearchOutputItemParam.Status.COMPLETED)
                            .tools(List.of());
            Object matches = trb.getMetadata().get(ToolSearchTool.METADATA_TOOLS);
            if (matches instanceof List<?> list && trb.getState() != ToolResultState.ERROR) {
                for (Object match : list) {
                    if (match instanceof Map<?, ?> schema) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> parameters =
                                (Map<String, Object>) schema.get("parameters");
                        @SuppressWarnings("unchecked")
                        Map<String, Object> outputSchema =
                                (Map<String, Object>) schema.get("output_schema");
                        ToolSchema loaded =
                                ToolSchema.builder()
                                        .name((String) schema.get("name"))
                                        .description((String) schema.get("description"))
                                        .parameters(parameters)
                                        .strict((Boolean) schema.get("strict"))
                                        .outputSchema(outputSchema)
                                        .deferLoading(true)
                                        .build();
                        FunctionTool function = mapFunctionTool(loaded, null, true);
                        if (loaded.getStrict() == null)
                            function = function.toBuilder().strict(JsonMissing.of()).build();
                        result.addTool(function);
                    }
                }
            }
            items.add(ResponseInputItem.ofToolSearchOutput(result.build()));
            return;
        }
        List<ContentBlock> outputBlocks = trb.getOutput();

        // When all output blocks are text, use the simpler string form;
        // when any non-text block is present (image/data), use the list form
        // to preserve mixed content order.
        boolean hasNonText = false;
        for (ContentBlock block : outputBlocks) {
            if (!(block instanceof TextBlock)) {
                hasNonText = true;
                break;
            }
        }

        ResponseInputItem.FunctionCallOutput.Builder fcoBuilder =
                ResponseInputItem.FunctionCallOutput.builder().callId(trb.getId());
        if (hasNonText) {
            fcoBuilder.outputOfResponseFunctionCallOutputItemList(
                    mapToolResultOutputItems(outputBlocks));
        } else {
            fcoBuilder.output(
                    ResponseInputItem.FunctionCallOutput.Output.ofString(
                            joinOutputText(outputBlocks)));
        }
        items.add(ResponseInputItem.ofFunctionCallOutput(fcoBuilder.build()));
    }

    /**
     * Maps tool result output blocks to a list of {@link ResponseFunctionCallOutputItem},
     * preserving the original block order for mixed text/image content.
     */
    private static List<ResponseFunctionCallOutputItem> mapToolResultOutputItems(
            List<ContentBlock> blocks) {
        List<ResponseFunctionCallOutputItem> result = new ArrayList<>();
        for (ContentBlock block : blocks) {
            if (block instanceof TextBlock tb) {
                result.add(
                        ResponseFunctionCallOutputItem.ofInputText(
                                ResponseInputTextContent.builder().text(tb.getText()).build()));
            } else if (block instanceof ImageBlock ib) {
                result.add(buildImageOutputItem(resolveImageUrl(ib.getSource())));
            } else if (block instanceof DataBlock db) {
                result.add(buildImageOutputItem(resolveDataBlockImageUrl(db)));
            } else if (block instanceof DocumentBlock document) {
                result.add(
                        ResponseFunctionCallOutputItem.ofInputText(
                                ResponseInputTextContent.builder()
                                        .text(DocumentReferenceRenderer.render(document))
                                        .build()));
            } else {
                throw new OpenAIOfficialModelException(
                        "Unsupported output block in ToolResultBlock: "
                                + block.getClass().getSimpleName());
            }
        }
        return result;
    }

    /**
     * Builds a {@link ResponseFunctionCallOutputItem} for an image URL.
     *
     * @param imageUrl the resolved image URL or data URI
     * @return an input_image variant of {@link ResponseFunctionCallOutputItem}
     */
    private static ResponseFunctionCallOutputItem buildImageOutputItem(String imageUrl) {
        return ResponseFunctionCallOutputItem.ofInputImage(
                ResponseInputImageContent.builder()
                        .imageUrl(imageUrl)
                        .detail(ResponseInputImageContent.Detail.of("auto"))
                        .build());
    }

    /**
     * Joins all {@link TextBlock} text in the given list with newline separators.
     *
     * @param blocks the output blocks (guaranteed non-null by {@link ToolResultBlock})
     * @return the joined text, or empty string if no text blocks are present
     */
    private static String joinOutputText(List<ContentBlock> blocks) {
        if (blocks.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (ContentBlock block : blocks) {
            if (block instanceof TextBlock tb) {
                if (sb.length() > 0) {
                    sb.append("\n");
                }
                sb.append(tb.getText());
            }
        }
        return sb.toString();
    }

    // ── Tool definition mapping ──────────────────────────────────

    private static List<Tool> mapTools(
            List<ToolSchema> tools, Boolean strictTools, boolean hasToolSearchServerTool) {
        List<Tool> result = new ArrayList<>();
        for (ToolSchema schema : tools) {
            if (schema.isToolSearch()) {
                result.add(
                        Tool.ofSearch(
                                com.openai.models.responses.ToolSearchTool.builder()
                                        .execution(
                                                com.openai.models.responses.ToolSearchTool.Execution
                                                        .CLIENT)
                                        .description(schema.getDescription())
                                        .parameters(JsonValue.from(schema.getParameters()))
                                        .build()));
                continue;
            }
            result.add(
                    Tool.ofFunction(mapFunctionTool(schema, strictTools, hasToolSearchServerTool)));
        }
        return result;
    }

    private static FunctionTool mapFunctionTool(
            ToolSchema schema, Boolean strictTools, boolean hasToolSearchServerTool) {
        // Resolve strict to a boolean upfront (tool-level > builder-level > false),
        boolean effectiveStrict =
                schema.getStrict() != null ? schema.getStrict() : Boolean.TRUE.equals(strictTools);

        FunctionTool.Builder builder =
                FunctionTool.builder()
                        .name(schema.getName())
                        .description(schema.getDescription())
                        .strict(effectiveStrict);

        Map<String, Object> parameters = schema.getParameters();
        if (parameters != null && !parameters.isEmpty()) {
            builder.parameters(buildParameters(parameters));
        } else {
            builder.parameters(buildParameters(emptyToolParameters(effectiveStrict)));
        }

        if (schema.getOutputSchema() != null && !schema.getOutputSchema().isEmpty()) {
            builder.outputSchema(buildOutputSchema(schema.getOutputSchema()));
        }

        if (Boolean.TRUE.equals(schema.getDeferLoading())) {
            if (!hasToolSearchServerTool) {
                throw new OpenAIOfficialModelException(
                        "Tool '"
                                + schema.getName()
                                + "' requests deferLoading, but no tool_search server tool is"
                                + " configured; deferred tools can only be loaded through"
                                + " tool_search.");
            }
            builder.deferLoading(true);
        }

        return builder.build();
    }

    private static FunctionTool.Parameters buildParameters(Map<String, Object> schema) {
        FunctionTool.Parameters.Builder builder = FunctionTool.Parameters.builder();
        for (Map.Entry<String, Object> entry : schema.entrySet()) {
            builder.putAdditionalProperty(entry.getKey(), JsonValue.from(entry.getValue()));
        }
        return builder.build();
    }

    private static FunctionTool.OutputSchema buildOutputSchema(Map<String, Object> schema) {
        FunctionTool.OutputSchema.Builder builder = FunctionTool.OutputSchema.builder();
        for (Map.Entry<String, Object> entry : schema.entrySet()) {
            builder.putAdditionalProperty(entry.getKey(), JsonValue.from(entry.getValue()));
        }
        return builder.build();
    }

    private static ResponseFormatTextJsonSchemaConfig.Schema buildSchema(
            Map<String, Object> schema) {
        ResponseFormatTextJsonSchemaConfig.Schema.Builder builder =
                ResponseFormatTextJsonSchemaConfig.Schema.builder();
        for (Map.Entry<String, Object> entry : schema.entrySet()) {
            builder.putAdditionalProperty(entry.getKey(), JsonValue.from(entry.getValue()));
        }
        return builder.build();
    }

    /**
     * Builds an empty parameters schema for tools without explicit parameters.
     *
     * <p>When {@code strict} is true, includes {@code additionalProperties: false} and
     * {@code required: []} per the OpenAI structured outputs spec. When false, omits
     * {@code additionalProperties}.
     */
    private static Map<String, Object> emptyToolParameters(boolean strict) {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("properties", Map.of());
        schema.put("required", List.of());
        if (strict) {
            schema.put("additionalProperties", false);
        }
        return schema;
    }

    // ── ToolChoice mapping ───────────────────────────────────────

    private static void mapToolChoice(ResponseCreateParams.Builder builder, ToolChoice choice) {
        if (choice instanceof ToolChoice.Auto) {
            builder.toolChoice(ToolChoiceOptions.AUTO);
        } else if (choice instanceof ToolChoice.None) {
            builder.toolChoice(ToolChoiceOptions.NONE);
        } else if (choice instanceof ToolChoice.Required) {
            builder.toolChoice(ToolChoiceOptions.REQUIRED);
        } else if (choice instanceof ToolChoice.Specific specific) {
            builder.toolChoice(ToolChoiceFunction.builder().name(specific.toolName()).build());
        } else {
            throw new OpenAIOfficialModelException(
                    "Unsupported ToolChoice type: " + choice.getClass().getSimpleName());
        }
    }

    // ── Helpers ──────────────────────────────────────────────────

    static String collectText(Msg msg) {
        List<?> blocks = msg.getContent();
        if (blocks == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (Object block : blocks) {
            if (block instanceof TextBlock tb) {
                if (sb.length() > 0) {
                    sb.append("\n");
                }
                sb.append(tb.getText());
            }
        }
        return sb.length() > 0 ? sb.toString() : null;
    }

    private static String collectAssistantText(Msg msg) {
        StringBuilder result = new StringBuilder();
        List<?> blocks = msg.getContent();
        if (blocks == null) {
            return null;
        }
        for (Object block : blocks) {
            if (block instanceof TextBlock textBlock) {
                if (result.length() > 0) {
                    result.append('\n');
                }
                result.append(textBlock.getText());
            } else if (block instanceof DocumentBlock document) {
                if (result.length() > 0) {
                    result.append('\n');
                }
                result.append(DocumentReferenceRenderer.render(document));
            }
        }
        return result.length() > 0 ? result.toString() : null;
    }

    /** Converts user documents for both direct mapping and multi-agent history merging. */
    static ResponseInputFile mapDocument(DocumentBlock document) {
        Source source = document.getSource();
        if (source instanceof FileIdSource fileId) {
            if (!"openai".equals(fileId.getProvider())
                    && !OpenAIOfficialConstants.PROVIDER_ID.equals(fileId.getProvider())) {
                throw new OpenAIOfficialModelException(
                        "OpenAI document input requires an OpenAI file id, got provider '"
                                + fileId.getProvider()
                                + "'.");
            }
            if (fileId.getFileId().isBlank()) {
                throw new OpenAIOfficialModelException("Document file id must not be blank.");
            }
            return ResponseInputFile.builder().fileId(fileId.getFileId()).build();
        }
        if (source instanceof Base64Source base64) {
            validateDocumentData(base64.getData());
            String mimeType =
                    documentMimeType(
                            document,
                            base64.getMediaType(),
                            "Set the MIME type for Base64 document input; use"
                                    + " DocumentBlock.mimeType or Base64Source.mediaType.");
            return ResponseInputFile.builder()
                    .filename(documentFilename(document.getName(), null))
                    .fileData("data:" + mimeType + ";base64," + base64.getData())
                    .build();
        }
        if (source instanceof URLSource urlSource) {
            String url = urlSource.getUrl();
            if (url.regionMatches(true, 0, "https://", 0, 8)
                    || url.regionMatches(true, 0, "http://", 0, 7)) {
                return ResponseInputFile.builder().fileUrl(url).build();
            }
            if (url.isBlank()
                    || (!url.regionMatches(true, 0, "file:", 0, 5)
                            && url.matches("^[a-zA-Z][a-zA-Z0-9+.-]*:.*")
                            && !url.matches("^[a-zA-Z]:.*"))) {
                throw new OpenAIOfficialModelException(
                        "Document URLs must use HTTP(S), file, or a local path.");
            }
            try {
                Path path =
                        url.regionMatches(true, 0, "file:", 0, 5)
                                ? Path.of(URI.create(url))
                                : Path.of(url);
                if (!Files.isRegularFile(path)) {
                    throw new IOException("Local document must be a regular file: " + path);
                }
                String sourceMimeType = urlSource.getMimeType();
                String mimeType =
                        documentMimeType(
                                document,
                                sourceMimeType,
                                "Set the MIME type for local document input; use"
                                        + " DocumentBlock.mimeType or URLSource.mimeType.");
                String data = MediaUtils.fileToBase64(path.toString());
                validateDocumentData(data);
                String name = documentFilename(document.getName(), path.getFileName().toString());
                return ResponseInputFile.builder()
                        .filename(name)
                        .fileData("data:" + mimeType + ";base64," + data)
                        .build();
            } catch (IOException | IllegalArgumentException e) {
                throw new OpenAIOfficialModelException(
                        "Cannot read local document: " + url, e, null);
            }
        }
        throw new OpenAIOfficialModelException(
                "Unsupported document source type: " + source.getClass().getSimpleName());
    }

    private static void validateDocumentData(String data) {
        if (data.isBlank()) {
            throw new OpenAIOfficialModelException("Document data must not be empty.");
        }
        // Raw Base64 may be padded or unpadded. Avoid allocating a decoded copy just to size it.
        long decodedSize = (long) data.length() * 3 / 4;
        if (data.endsWith("==")) {
            decodedSize -= 2;
        } else if (data.endsWith("=")) {
            decodedSize--;
        }
        if (decodedSize > MAX_DOCUMENT_SIZE_BYTES) {
            throw new OpenAIOfficialModelException(
                    "Document data exceeds the 50 MB decoded-size limit.");
        }
    }

    private static String documentMimeType(
            DocumentBlock document, String sourceMimeType, String missingMimeTypeMessage) {
        String mimeType = document.getMimeType();
        if (mimeType == null || mimeType.isBlank()) {
            mimeType = sourceMimeType;
        }
        if (mimeType == null || mimeType.isBlank()) {
            throw new OpenAIOfficialModelException(missingMimeTypeMessage);
        }
        return mimeType;
    }

    private static String documentFilename(String name, String fallbackName) {
        if (name != null && !name.isBlank()) {
            return name;
        }
        if (fallbackName != null && !fallbackName.isBlank()) {
            return fallbackName;
        }
        throw new OpenAIOfficialModelException("Set DocumentBlock.name for document input.");
    }

    static String resolveImageUrl(Source source) {
        if (source instanceof URLSource urlSource) {
            return urlSource.getUrl();
        }
        if (source instanceof Base64Source base64) {
            return "data:" + base64.getMediaType() + ";base64," + base64.getData();
        }
        throw new OpenAIOfficialModelException(
                "Unsupported image source type: " + source.getClass().getSimpleName());
    }

    static String resolveDataBlockImageUrl(DataBlock db) {
        Source source = db.getSource();
        if (source instanceof URLSource urlSource) {
            return urlSource.getUrl();
        }
        if (source instanceof Base64Source base64) {
            String mediaType = base64.getMediaType();
            if (mediaType == null || !mediaType.startsWith("image/")) {
                throw new OpenAIOfficialModelException(
                        "Non-image DataBlock is not supported by the"
                                + " openai-official provider.");
            }
            return "data:" + mediaType + ";base64," + base64.getData();
        }
        throw new OpenAIOfficialModelException(
                "Unsupported DataBlock source type: " + source.getClass().getSimpleName());
    }

    private static String asString(Object value) {
        if (value == null) {
            return null;
        }
        return value.toString();
    }
}
