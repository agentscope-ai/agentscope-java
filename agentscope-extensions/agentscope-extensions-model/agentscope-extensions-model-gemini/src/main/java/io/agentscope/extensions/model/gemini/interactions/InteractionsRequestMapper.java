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
package io.agentscope.extensions.model.gemini.interactions;

import com.fasterxml.jackson.core.type.TypeReference;
import com.google.genai.gaos.models.interactions.AllowedTools;
import com.google.genai.gaos.models.interactions.Content;
import com.google.genai.gaos.models.interactions.CreateModelInteraction;
import com.google.genai.gaos.models.interactions.CreateModelInteractionResponseFormat;
import com.google.genai.gaos.models.interactions.Function;
import com.google.genai.gaos.models.interactions.FunctionCallStep;
import com.google.genai.gaos.models.interactions.FunctionResultStep;
import com.google.genai.gaos.models.interactions.FunctionResultStepResultUnion;
import com.google.genai.gaos.models.interactions.FunctionResultSubcontent;
import com.google.genai.gaos.models.interactions.GenerationConfig;
import com.google.genai.gaos.models.interactions.InteractionsInput;
import com.google.genai.gaos.models.interactions.Model;
import com.google.genai.gaos.models.interactions.ModelOutputStep;
import com.google.genai.gaos.models.interactions.Step;
import com.google.genai.gaos.models.interactions.TextContent;
import com.google.genai.gaos.models.interactions.TextResponseFormat;
import com.google.genai.gaos.models.interactions.TextResponseFormatMimeType;
import com.google.genai.gaos.models.interactions.ThinkingLevel;
import com.google.genai.gaos.models.interactions.ThinkingSummaries;
import com.google.genai.gaos.models.interactions.ThoughtStep;
import com.google.genai.gaos.models.interactions.ThoughtSummaryContent;
import com.google.genai.gaos.models.interactions.Tool;
import com.google.genai.gaos.models.interactions.ToolChoiceConfig;
import com.google.genai.gaos.models.interactions.ToolChoiceType;
import com.google.genai.gaos.models.interactions.UserInputStep;
import com.google.genai.gaos.models.operations.CreateInteractionRequest;
import com.google.genai.gaos.models.operations.CreateInteractionRequestBody;
import com.google.genai.gaos.utils.JSON;
import io.agentscope.core.formatter.DocumentReferenceRenderer;
import io.agentscope.core.formatter.JsonSchema;
import io.agentscope.core.formatter.ResponseFormat;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.HintBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.model.ToolSchema;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Maps AgentScope {@link Msg} histories, {@link ToolSchema}s, and {@link GenerateOptions} into
 * stateless Gemini Interactions API requests ({@code store=false}, {@code
 * automaticContinuation=false}), failing fast on unsupported fields or stateful overrides.
 */
public final class InteractionsRequestMapper {

    private static final Logger log = LoggerFactory.getLogger(InteractionsRequestMapper.class);

    private static final TypeReference<Map<String, Object>> MAP_TYPE_REF = new TypeReference<>() {};

    private InteractionsRequestMapper() {}

    /**
     * Convenience overload without multi-agent conversation formatting.
     */
    public static CreateModelInteraction mapRequest(
            List<Msg> messages,
            List<ToolSchema> tools,
            GenerateOptions effectiveOptions,
            String configuredModelName,
            String configuredApiKey,
            String configuredBaseUrl,
            boolean defaultStreamEnabled) {
        return mapRequest(
                messages,
                tools,
                effectiveOptions,
                configuredModelName,
                configuredApiKey,
                configuredBaseUrl,
                defaultStreamEnabled,
                null);
    }

    /**
     * Maps AgentScope inputs to a stateless {@link CreateModelInteraction} request body.
     *
     * @param messages conversation history
     * @param tools local function schemas
     * @param effectiveOptions merged per-request and default options
     * @param configuredModelName model name configured on the client/model
     * @param configuredApiKey API key configured on the client/model
     * @param configuredBaseUrl base URL configured on the client/model
     * @param defaultStreamEnabled fallback streaming flag when options leave stream unset
     * @param multiAgentFormatter optional multi-agent formatter
     * @return validated {@link CreateModelInteraction} with {@code store=false}
     */
    public static CreateModelInteraction mapRequest(
            List<Msg> messages,
            List<ToolSchema> tools,
            GenerateOptions effectiveOptions,
            String configuredModelName,
            String configuredApiKey,
            String configuredBaseUrl,
            boolean defaultStreamEnabled,
            InteractionsMultiAgentFormatter multiAgentFormatter) {
        GenerateOptions options =
                effectiveOptions != null ? effectiveOptions : GenerateOptions.builder().build();

        String modelName =
                hasText(options.getModelName()) ? options.getModelName() : configuredModelName;
        if (!hasText(modelName)) {
            throw invalidRequest("modelName must not be blank", configuredModelName);
        }

        validateOptions(options, modelName, configuredApiKey, configuredBaseUrl);
        if (messages == null || messages.isEmpty()) {
            throw invalidRequest("messages must not be null or empty", modelName);
        }

        boolean stream = options.getStream() != null ? options.getStream() : defaultStreamEnabled;

        InteractionsMultiAgentFormatter.FormattedSteps formatted =
                multiAgentFormatter != null
                        ? multiAgentFormatter.format(messages)
                        : formatDirectSteps(messages, modelName);

        if (formatted.steps().isEmpty()) {
            throw invalidRequest(
                    "Conversation must include at least one non-system input step", modelName);
        }

        CreateModelInteraction.Builder builder =
                CreateModelInteraction.builder().model(Model.of(modelName)).store(false).stream(
                                stream)
                        .input(InteractionsInput.ofStep(formatted.steps()));

        if (hasText(formatted.systemInstruction())) {
            builder.systemInstruction(formatted.systemInstruction());
        }

        if (tools != null && !tools.isEmpty()) {
            builder.tools(mapTools(tools, modelName));
        }

        GenerationConfig generationConfig = mapGenerationConfig(options, modelName);
        if (generationConfig != null) {
            builder.generationConfig(generationConfig);
        }

        CreateModelInteractionResponseFormat responseFormat =
                mapResponseFormat(options.getResponseFormat(), modelName);
        if (responseFormat != null) {
            builder.responseFormat(responseFormat);
        }

        return builder.build();
    }

    /**
     * Wraps a {@link CreateModelInteraction} in an SDK {@link CreateInteractionRequest} with {@code
     * automaticContinuation(false)} explicitly enforced.
     *
     * @param body the stateless model interaction payload
     * @return SDK request with automatic continuation disabled
     */
    public static CreateInteractionRequest wrapStatelessRequest(CreateModelInteraction body) {
        Objects.requireNonNull(body, "body must not be null");
        return CreateInteractionRequest.builder()
                .body(CreateInteractionRequestBody.of(body))
                .automaticContinuation(false)
                .build();
    }

    static InteractionsMultiAgentFormatter.FormattedSteps formatDirectSteps(
            List<Msg> messages, String modelName) {
        StringBuilder systemBuilder = new StringBuilder();
        List<Step> steps = new ArrayList<>();
        int index = 0;

        while (index < messages.size() && messages.get(index).getRole() == MsgRole.SYSTEM) {
            Msg sysMsg = messages.get(index);
            appendSystemText(systemBuilder, sysMsg);
            List<Content> leadingSpilloverMedia = extractLeadingSystemMedia(sysMsg);
            if (!leadingSpilloverMedia.isEmpty()) {
                steps.add(UserInputStep.builder().content(leadingSpilloverMedia).build());
            }
            index++;
        }

        for (; index < messages.size(); index++) {
            steps.addAll(mapNonLeadingMessageSteps(messages.get(index), modelName));
        }

        String systemInstruction = systemBuilder.length() > 0 ? systemBuilder.toString() : null;
        return new InteractionsMultiAgentFormatter.FormattedSteps(systemInstruction, steps);
    }

    static void appendSystemText(StringBuilder systemBuilder, Msg sysMsg) {
        if (sysMsg == null || sysMsg.getContent() == null) {
            return;
        }
        for (ContentBlock block : sysMsg.getContent()) {
            String text = extractTextOrHint(block);
            if (text != null && !text.isEmpty()) {
                if (systemBuilder.length() > 0) {
                    systemBuilder.append("\n\n");
                }
                systemBuilder.append(text);
            } else if (block instanceof DocumentBlock doc) {
                String rendered = DocumentReferenceRenderer.render(doc);
                if (rendered != null && !rendered.isEmpty()) {
                    if (systemBuilder.length() > 0) {
                        systemBuilder.append("\n\n");
                    }
                    systemBuilder.append(rendered);
                }
            }
        }
    }

    static List<Content> extractLeadingSystemMedia(Msg sysMsg) {
        List<Content> media = new ArrayList<>();
        if (sysMsg == null || sysMsg.getContent() == null) {
            return media;
        }
        for (ContentBlock block : sysMsg.getContent()) {
            if (!(block instanceof TextBlock)
                    && !(block instanceof HintBlock)
                    && !(block instanceof DocumentBlock)) {
                media.add(InteractionsMediaConverter.toContent(block));
            }
        }
        return media;
    }

    static List<Step> mapNonLeadingMessageSteps(Msg msg, String modelName) {
        if (msg == null) {
            return List.of();
        }
        MsgRole role = msg.getRole();
        if (role == MsgRole.ASSISTANT) {
            return mapAssistantSteps(msg, modelName);
        }
        if (role == MsgRole.USER || role == MsgRole.TOOL || role == MsgRole.SYSTEM) {
            return mapUserOrToolOrMidSystemSteps(msg, role, modelName);
        }
        throw invalidRequest("Unsupported message role: " + role, modelName);
    }

    private static List<Step> mapUserOrToolOrMidSystemSteps(
            Msg msg, MsgRole role, String modelName) {
        List<Step> steps = new ArrayList<>();
        List<Content> pendingContent = new ArrayList<>();
        boolean allowNativeDocument = role == MsgRole.USER;

        for (ContentBlock block : safeBlocks(msg)) {
            if (block instanceof ToolResultBlock toolResult) {
                flushUserInputStep(steps, pendingContent);
                steps.add(mapToolResultStep(toolResult, modelName));
            } else {
                addContentBlock(pendingContent, block, allowNativeDocument);
            }
        }
        flushUserInputStep(steps, pendingContent);
        return steps;
    }

    private static List<Step> mapAssistantSteps(Msg msg, String modelName) {
        List<Step> steps = new ArrayList<>();
        List<Content> pendingModelContent = new ArrayList<>();

        for (ContentBlock block : safeBlocks(msg)) {
            if (block instanceof ThinkingBlock thinkingBlock) {
                flushModelOutputStep(steps, pendingModelContent);
                steps.addAll(mapThinkingSteps(thinkingBlock));
            } else if (block instanceof ToolUseBlock toolUseBlock) {
                flushModelOutputStep(steps, pendingModelContent);
                steps.add(mapToolUseStep(toolUseBlock, modelName));
            } else {
                addContentBlock(pendingModelContent, block, false);
            }
        }
        flushModelOutputStep(steps, pendingModelContent);
        return steps;
    }

    private static List<Step> mapThinkingSteps(ThinkingBlock thinkingBlock) {
        Map<String, Object> metadata = thinkingBlock.getMetadata();
        Object rawThoughts =
                metadata != null
                        ? metadata.get(GeminiInteractionsConstants.METADATA_THOUGHTS)
                        : null;
        if (!(rawThoughts instanceof List<?> entries) || entries.isEmpty()) {
            if (hasText(thinkingBlock.getThinking())) {
                log.debug(
                        "Skipping unsigned ThinkingBlock because Interactions API requires"
                                + " ThoughtStep.signature for replay");
            }
            return List.of();
        }

        List<Step> thoughtSteps = new ArrayList<>();
        for (Object item : entries) {
            if (!(item instanceof Map<?, ?> entry)) {
                continue;
            }
            Object sigObj = entry.get(GeminiInteractionsConstants.THOUGHT_SIGNATURE_KEY);
            if (!(sigObj instanceof String signature) || signature.isBlank()) {
                log.debug("Skipping ThoughtStep entry without signature");
                continue;
            }
            ThoughtStep.Builder builder = ThoughtStep.builder().signature(signature);
            Object summaryObj = entry.get(GeminiInteractionsConstants.THOUGHT_SUMMARY_KEY);
            if (summaryObj instanceof String summary && !summary.isEmpty()) {
                List<ThoughtSummaryContent> summaryContents = List.of(new TextContent(summary));
                builder.summary(summaryContents);
            }
            thoughtSteps.add(builder.build());
        }
        return thoughtSteps;
    }

    private static FunctionCallStep mapToolUseStep(ToolUseBlock block, String modelName) {
        String id = block.getId();
        String name = block.getName();
        if (!hasText(id) || !hasText(name)) {
            throw invalidRequest(
                    "ToolUseBlock requires non-blank id and name for Interactions API", modelName);
        }
        Map<String, Object> arguments = resolveToolUseArguments(block, modelName);
        return FunctionCallStep.builder().id(id).name(name).arguments(arguments).build();
    }

    private static Map<String, Object> resolveToolUseArguments(
            ToolUseBlock block, String modelName) {
        Map<String, Object> input = block.getInput();
        if (input != null && !input.isEmpty()) {
            return input;
        }
        String rawContent = block.getContent();
        if (hasText(rawContent)) {
            try {
                Map<String, Object> parsed = JSON.getMapper().readValue(rawContent, MAP_TYPE_REF);
                return parsed != null ? parsed : Map.of();
            } catch (Exception e) {
                throw new GeminiInteractionsModelException(
                        "Failed to parse ToolUseBlock JSON arguments for tool '"
                                + block.getName()
                                + "': "
                                + e.getMessage(),
                        e,
                        modelName);
            }
        }
        return input != null ? input : Map.of();
    }

    private static FunctionResultStep mapToolResultStep(ToolResultBlock block, String modelName) {
        String callId = block.getId();
        if (!hasText(callId)) {
            throw invalidRequest(
                    "ToolResultBlock requires non-blank id (call_id) for Interactions API",
                    modelName);
        }

        FunctionResultStep.Builder builder =
                FunctionResultStep.builder().callId(callId).result(mapToolResultUnion(block));
        if (hasText(block.getName())) {
            builder.name(block.getName());
        }
        ToolResultState state = block.getState();
        if (state == ToolResultState.ERROR
                || state == ToolResultState.DENIED
                || state == ToolResultState.INTERRUPTED) {
            builder.isError(true);
        }
        return builder.build();
    }

    private static FunctionResultStepResultUnion mapToolResultUnion(ToolResultBlock block) {
        List<ContentBlock> output = block.getOutput();
        if (output == null || output.isEmpty()) {
            return FunctionResultStepResultUnion.of("");
        }

        boolean hasRichMedia = false;
        for (ContentBlock item : output) {
            if (!(item instanceof TextBlock)
                    && !(item instanceof HintBlock)
                    && !(item instanceof DocumentBlock)) {
                hasRichMedia = true;
                break;
            }
            if (item instanceof DocumentBlock) {
                hasRichMedia = true;
                break;
            }
        }

        if (!hasRichMedia) {
            StringBuilder textOut = new StringBuilder();
            for (ContentBlock item : output) {
                String txt = extractTextOrHint(item);
                if (txt != null) {
                    if (textOut.length() > 0) {
                        textOut.append("\n");
                    }
                    textOut.append(txt);
                }
            }
            return FunctionResultStepResultUnion.of(textOut.toString());
        }

        List<FunctionResultSubcontent> subcontents = new ArrayList<>();
        for (ContentBlock item : output) {
            String txt = extractTextOrHint(item);
            if (txt != null) {
                subcontents.add(new TextContent(txt));
            } else {
                subcontents.add(InteractionsMediaConverter.toFunctionResultSubcontent(item));
            }
        }
        return FunctionResultStepResultUnion.of(subcontents);
    }

    static void addContentBlock(
            List<Content> target, ContentBlock block, boolean allowNativeDocument) {
        if (block instanceof TextBlock textBlock) {
            target.add(new TextContent(textBlock.getText() != null ? textBlock.getText() : ""));
            return;
        }
        if (block instanceof HintBlock hintBlock) {
            if (hintBlock.getHint() != null) {
                target.add(new TextContent(hintBlock.getHint()));
            }
            return;
        }
        if (block instanceof DocumentBlock docBlock && !allowNativeDocument) {
            String rendered = DocumentReferenceRenderer.render(docBlock);
            if (rendered != null) {
                target.add(new TextContent(rendered));
            }
            return;
        }
        target.add(InteractionsMediaConverter.toContent(block));
    }

    private static void flushUserInputStep(List<Step> steps, List<Content> pending) {
        if (!pending.isEmpty()) {
            steps.add(UserInputStep.builder().content(List.copyOf(pending)).build());
            pending.clear();
        }
    }

    private static void flushModelOutputStep(List<Step> steps, List<Content> pending) {
        if (!pending.isEmpty()) {
            steps.add(ModelOutputStep.builder().content(List.copyOf(pending)).build());
            pending.clear();
        }
    }

    private static List<Tool> mapTools(List<ToolSchema> tools, String modelName) {
        List<Tool> mapped = new ArrayList<>(tools.size());
        for (ToolSchema schema : tools) {
            if (schema == null) {
                throw invalidRequest("ToolSchema entry must not be null", modelName);
            }
            if (schema.isToolSearch() || Boolean.TRUE.equals(schema.getDeferLoading())) {
                throw invalidRequest(
                        "ToolSearch and deferLoading are not supported in stateless Slice 1"
                                + " (tool: "
                                + schema.getName()
                                + ")",
                        modelName);
            }
            if (!hasText(schema.getName())) {
                throw invalidRequest("ToolSchema name must not be blank", modelName);
            }
            Function.Builder fnBuilder = Function.builder().name(schema.getName());
            if (schema.getDescription() != null) {
                fnBuilder.description(schema.getDescription());
            }
            if (schema.getParameters() != null) {
                fnBuilder.parameters(schema.getParameters());
            }
            mapped.add(fnBuilder.build());
        }
        return mapped;
    }

    private static GenerationConfig mapGenerationConfig(GenerateOptions options, String modelName) {
        GenerationConfig.Builder builder = GenerationConfig.builder();
        boolean populated = false;

        if (options.getTemperature() != null) {
            builder.temperature(options.getTemperature().floatValue());
            populated = true;
        }
        if (options.getTopP() != null) {
            builder.topP(options.getTopP().floatValue());
            populated = true;
        }
        if (options.getMaxTokens() != null) {
            builder.maxOutputTokens(options.getMaxTokens());
            populated = true;
        }
        if (options.getSeed() != null) {
            long seed = options.getSeed();
            if (seed < Integer.MIN_VALUE || seed > Integer.MAX_VALUE) {
                throw invalidRequest(
                        "seed must fit within signed 32-bit integer range: " + seed, modelName);
            }
            builder.seed((int) seed);
            populated = true;
        }
        if (hasText(options.getReasoningEffort())) {
            builder.thinkingLevel(mapThinkingLevel(options.getReasoningEffort(), modelName));
            populated = true;
        }
        if (options.getIncludeThoughts() != null) {
            builder.thinkingSummaries(
                    Boolean.TRUE.equals(options.getIncludeThoughts())
                            ? ThinkingSummaries.AUTO
                            : ThinkingSummaries.NONE);
            populated = true;
        }
        if (options.getToolChoice() != null) {
            builder.toolChoice(mapToolChoice(options.getToolChoice()));
            populated = true;
        }

        return populated ? builder.build() : null;
    }

    private static ThinkingLevel mapThinkingLevel(String reasoningEffort, String modelName) {
        String normalized = reasoningEffort.trim().toLowerCase(Locale.ROOT);
        switch (normalized) {
            case "minimal":
                return ThinkingLevel.MINIMAL;
            case "low":
                return ThinkingLevel.LOW;
            case "medium":
                return ThinkingLevel.MEDIUM;
            case "high":
                return ThinkingLevel.HIGH;
            case "xhigh":
                return ThinkingLevel.XHIGH;
            default:
                throw invalidRequest(
                        "Unsupported reasoningEffort '"
                                + reasoningEffort
                                + "'; expected one of: minimal, low, medium, high, xhigh",
                        modelName);
        }
    }

    private static com.google.genai.gaos.models.interactions.ToolChoice mapToolChoice(
            ToolChoice toolChoice) {
        if (toolChoice instanceof ToolChoice.Auto) {
            return com.google.genai.gaos.models.interactions.ToolChoice.of(ToolChoiceType.AUTO);
        }
        if (toolChoice instanceof ToolChoice.None) {
            return com.google.genai.gaos.models.interactions.ToolChoice.of(ToolChoiceType.NONE);
        }
        if (toolChoice instanceof ToolChoice.Required) {
            return com.google.genai.gaos.models.interactions.ToolChoice.of(ToolChoiceType.ANY);
        }
        if (toolChoice instanceof ToolChoice.Specific specific) {
            return com.google.genai.gaos.models.interactions.ToolChoice.of(
                    ToolChoiceConfig.builder()
                            .allowedTools(
                                    AllowedTools.builder()
                                            .mode(ToolChoiceType.ANY)
                                            .tools(List.of(specific.toolName()))
                                            .build())
                            .build());
        }
        throw new IllegalArgumentException(
                "Unsupported ToolChoice type: " + toolChoice.getClass().getName());
    }

    private static CreateModelInteractionResponseFormat mapResponseFormat(
            ResponseFormat responseFormat, String modelName) {
        if (responseFormat == null) {
            return null;
        }
        String type = responseFormat.getType();
        if (!hasText(type) || "text".equalsIgnoreCase(type)) {
            return null;
        }
        if ("json_object".equalsIgnoreCase(type)) {
            TextResponseFormat textFormat =
                    TextResponseFormat.builder()
                            .mimeType(TextResponseFormatMimeType.APPLICATION_JSON)
                            .build();
            return CreateModelInteractionResponseFormat.of(
                    com.google.genai.gaos.models.interactions.ResponseFormat.of(textFormat));
        }
        if ("json_schema".equalsIgnoreCase(type)) {
            JsonSchema jsonSchema = responseFormat.getJsonSchema();
            if (jsonSchema == null || jsonSchema.getSchema() == null) {
                throw invalidRequest(
                        "ResponseFormat 'json_schema' requires a non-null JsonSchema with schema"
                                + " definition",
                        modelName);
            }
            TextResponseFormat textFormat =
                    TextResponseFormat.builder()
                            .mimeType(TextResponseFormatMimeType.APPLICATION_JSON)
                            .schema(jsonSchema.getSchema())
                            .build();
            return CreateModelInteractionResponseFormat.of(
                    com.google.genai.gaos.models.interactions.ResponseFormat.of(textFormat));
        }
        throw invalidRequest("Unsupported ResponseFormat type: " + type, modelName);
    }

    private static void validateOptions(
            GenerateOptions options,
            String modelName,
            String configuredApiKey,
            String configuredBaseUrl) {
        if (options.getAdditionalBodyParams() != null
                && !options.getAdditionalBodyParams().isEmpty()) {
            throw invalidRequest(
                    "additionalBodyParams are not supported in stateless Slice 1 (found keys: "
                            + options.getAdditionalBodyParams().keySet()
                            + ")",
                    modelName);
        }
        if (hasText(options.getApiKey())
                && !Objects.equals(options.getApiKey(), configuredApiKey)) {
            throw invalidRequest(
                    "Per-request apiKey override is not supported on GeminiInteractionsChatModel",
                    modelName);
        }
        if (hasText(options.getBaseUrl())
                && !Objects.equals(options.getBaseUrl(), configuredBaseUrl)) {
            throw invalidRequest(
                    "Per-request baseUrl override is not supported on GeminiInteractionsChatModel",
                    modelName);
        }
        if (hasText(options.getEndpointPath())) {
            throw invalidRequest(
                    "endpointPath override is not supported on GeminiInteractionsChatModel",
                    modelName);
        }
        if (options.getAdditionalHeaders() != null && !options.getAdditionalHeaders().isEmpty()) {
            throw invalidRequest(
                    "Per-request additionalHeaders are not supported on"
                            + " GeminiInteractionsChatModel",
                    modelName);
        }
        if (options.getAdditionalQueryParams() != null
                && !options.getAdditionalQueryParams().isEmpty()) {
            throw invalidRequest(
                    "Per-request additionalQueryParams are not supported on"
                            + " GeminiInteractionsChatModel",
                    modelName);
        }
        rejectUnsupportedOption(options.getTopK(), "topK", modelName);
        rejectUnsupportedOption(options.getFrequencyPenalty(), "frequencyPenalty", modelName);
        rejectUnsupportedOption(options.getPresencePenalty(), "presencePenalty", modelName);
        rejectUnsupportedOption(options.getThinkingBudget(), "thinkingBudget", modelName);
        rejectUnsupportedOption(options.getCacheControl(), "cacheControl", modelName);
        rejectUnsupportedOption(options.getParallelToolCalls(), "parallelToolCalls", modelName);
        rejectUnsupportedOption(options.getMaxCompletionTokens(), "maxCompletionTokens", modelName);
    }

    private static void rejectUnsupportedOption(Object value, String optionName, String modelName) {
        if (value != null) {
            throw invalidRequest(
                    "GenerateOptions."
                            + optionName
                            + " is not supported by Gemini Interactions API Slice 1",
                    modelName);
        }
    }

    private static GeminiInteractionsModelException invalidRequest(
            String message, String modelName) {
        return new GeminiInteractionsModelException(message, null, modelName, null, null, false);
    }

    static String extractTextOrHint(ContentBlock block) {
        if (block instanceof TextBlock textBlock) {
            return textBlock.getText();
        }
        if (block instanceof HintBlock hintBlock) {
            return hintBlock.getHint();
        }
        return null;
    }

    private static List<ContentBlock> safeBlocks(Msg msg) {
        return msg.getContent() != null ? msg.getContent() : List.of();
    }

    static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
