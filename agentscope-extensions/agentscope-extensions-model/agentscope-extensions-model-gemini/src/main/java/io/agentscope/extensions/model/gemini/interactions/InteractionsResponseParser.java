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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.google.genai.gaos.models.interactions.Content;
import com.google.genai.gaos.models.interactions.Error;
import com.google.genai.gaos.models.interactions.FunctionCallStep;
import com.google.genai.gaos.models.interactions.Interaction;
import com.google.genai.gaos.models.interactions.InteractionSseEventInteraction;
import com.google.genai.gaos.models.interactions.InteractionSseEventInteractionStatus;
import com.google.genai.gaos.models.interactions.InteractionStatus;
import com.google.genai.gaos.models.interactions.ModelOutputStep;
import com.google.genai.gaos.models.interactions.ServiceTier;
import com.google.genai.gaos.models.interactions.Status;
import com.google.genai.gaos.models.interactions.Step;
import com.google.genai.gaos.models.interactions.TextContent;
import com.google.genai.gaos.models.interactions.ThoughtStep;
import com.google.genai.gaos.models.interactions.ThoughtSummaryContent;
import com.google.genai.gaos.models.interactions.Usage;
import com.google.genai.gaos.utils.JSON;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.tool.ToolValidator;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Parses non-streaming Gemini Interactions API {@link Interaction} responses (and terminal SSE
 * fallback interactions) into AgentScope {@link ChatResponse} instances.
 */
public final class InteractionsResponseParser {

    private static final Logger log = LoggerFactory.getLogger(InteractionsResponseParser.class);

    private InteractionsResponseParser() {}

    /**
     * Parses a non-streaming {@link Interaction} response into a {@link ChatResponse}.
     *
     * @param interaction the Interactions API response object
     * @param startTime request start timestamp for latency calculation
     * @param modelName target model name for error context
     * @return parsed {@link ChatResponse}
     */
    public static ChatResponse parse(Interaction interaction, Instant startTime, String modelName) {
        if (interaction == null) {
            throw new GeminiInteractionsModelException(
                    "Empty Interaction returned by Gemini Interactions API", modelName);
        }
        String statusValue = interaction.status().map(InteractionStatus::value).orElse(null);
        if ("failed".equalsIgnoreCase(statusValue)) {
            throw buildFailedInteractionException(
                    interaction.errors().orElse(List.of()), modelName);
        }

        return parseCommon(
                interaction.id().orElse(null),
                statusValue,
                interaction.steps().orElse(List.of()),
                interaction.outputText().orElse(null),
                interaction.usage().orElse(null),
                interaction.created().orElse(null),
                interaction.updated().orElse(null),
                interaction.serviceTier().orElse(null),
                interaction.continuationToken().orElse(null),
                startTime,
                modelName);
    }

    static ChatResponse parseFromSseInteraction(
            InteractionSseEventInteraction sseInteraction, Instant startTime, String modelName) {
        String statusValue =
                sseInteraction
                        .status()
                        .map(InteractionSseEventInteractionStatus::value)
                        .orElse(null);
        if ("failed".equalsIgnoreCase(statusValue)) {
            throw new GeminiInteractionsModelException(
                    "Gemini Interactions stream terminated with status=failed", modelName);
        }
        return parseCommon(
                sseInteraction.id().orElse(null),
                statusValue,
                sseInteraction.steps().orElse(List.of()),
                null,
                sseInteraction.usage().orElse(null),
                sseInteraction.created().orElse(null),
                sseInteraction.updated().orElse(null),
                sseInteraction.serviceTier().orElse(null),
                sseInteraction.continuationToken().orElse(null),
                startTime,
                modelName);
    }

    private static ChatResponse parseCommon(
            String id,
            String statusValue,
            List<Step> steps,
            String outputTextFallback,
            Usage usage,
            String created,
            String updated,
            ServiceTier serviceTier,
            String continuationToken,
            Instant startTime,
            String modelName) {
        StringBuilder thinkingBuilder = new StringBuilder();
        List<Map<String, Object>> thoughtEntries = new ArrayList<>();
        StringBuilder textBuilder = new StringBuilder();
        List<ToolUseBlock> toolCalls = new ArrayList<>();
        Status modelOutputError = null;

        for (Step step : steps) {
            if (step instanceof ThoughtStep thoughtStep) {
                collectThoughtStep(thoughtStep, thinkingBuilder, thoughtEntries);
            } else if (step instanceof ModelOutputStep outputStep) {
                collectModelOutputStep(outputStep, textBuilder);
                if (outputStep.error().isPresent()) {
                    modelOutputError = outputStep.error().get();
                }
            } else if (step instanceof FunctionCallStep callStep) {
                toolCalls.add(parseFunctionCallStep(callStep, modelName));
            } else if (step != null) {
                log.debug(
                        "Ignoring unsupported Interaction step type in Slice 1: {}",
                        step.getClass().getSimpleName());
            }
        }

        if (steps.isEmpty() && outputTextFallback != null && !outputTextFallback.isEmpty()) {
            textBuilder.append(outputTextFallback);
        }

        if (modelOutputError != null
                && textBuilder.length() == 0
                && toolCalls.isEmpty()
                && thinkingBuilder.length() == 0
                && thoughtEntries.isEmpty()) {
            throw new GeminiInteractionsModelException(
                    "ModelOutputStep returned error"
                            + modelOutputError.message().map(m -> ": " + m).orElse(""),
                    null,
                    modelName,
                    modelOutputError.code().orElse(null),
                    null,
                    false);
        }

        List<ContentBlock> contentBlocks = new ArrayList<>();
        if (thinkingBuilder.length() > 0 || !thoughtEntries.isEmpty()) {
            ThinkingBlock.Builder thinkingBlockBuilder =
                    ThinkingBlock.builder().thinking(thinkingBuilder.toString());
            if (!thoughtEntries.isEmpty()) {
                thinkingBlockBuilder.metadata(
                        Map.of(
                                GeminiInteractionsConstants.METADATA_THOUGHTS,
                                List.copyOf(thoughtEntries)));
            }
            contentBlocks.add(thinkingBlockBuilder.build());
        }
        if (textBuilder.length() > 0) {
            contentBlocks.add(TextBlock.builder().text(textBuilder.toString()).build());
        }
        contentBlocks.addAll(toolCalls);

        String normalizedId = (id != null && !id.isBlank()) ? id : null;
        Map<String, Object> metadata =
                buildMetadata(
                        normalizedId,
                        statusValue,
                        created,
                        updated,
                        serviceTier,
                        continuationToken);

        return ChatResponse.builder()
                .id(normalizedId)
                .content(contentBlocks)
                .usage(toChatUsage(usage, startTime))
                .metadata(metadata)
                .finishReason(mapFinishReason(statusValue))
                .build();
    }

    private static void collectThoughtStep(
            ThoughtStep thoughtStep,
            StringBuilder thinkingBuilder,
            List<Map<String, Object>> thoughtEntries) {
        StringBuilder stepSummary = new StringBuilder();
        for (ThoughtSummaryContent item : thoughtStep.summary().orElse(List.of())) {
            if (item instanceof TextContent textContent) {
                String txt = textContent.text().orElse("");
                if (!txt.isEmpty()) {
                    thinkingBuilder.append(txt);
                    stepSummary.append(txt);
                }
            }
        }
        String signature = thoughtStep.signature().orElse(null);
        if (signature != null && !signature.isBlank()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put(GeminiInteractionsConstants.THOUGHT_SIGNATURE_KEY, signature);
            if (stepSummary.length() > 0) {
                entry.put(GeminiInteractionsConstants.THOUGHT_SUMMARY_KEY, stepSummary.toString());
            }
            thoughtEntries.add(Collections.unmodifiableMap(entry));
        }
    }

    private static void collectModelOutputStep(
            ModelOutputStep outputStep, StringBuilder textBuilder) {
        for (Content item : outputStep.content().orElse(List.of())) {
            if (item instanceof TextContent textContent) {
                String txt = textContent.text().orElse("");
                if (!txt.isEmpty()) {
                    textBuilder.append(txt);
                }
            }
        }
    }

    private static ToolUseBlock parseFunctionCallStep(FunctionCallStep callStep, String modelName) {
        String callId = callStep.id().orElse(null);
        String name = callStep.name().orElse(null);
        if (!ToolValidator.requireNonBlank(GeminiInteractionsConstants.PROVIDER_ID, name, callId)) {
            throw new GeminiInteractionsModelException(
                    "FunctionCallStep missing required non-blank id or name", modelName);
        }
        Map<String, Object> args = callStep.arguments().orElse(Map.of());
        String jsonArgs = serializeArguments(args, modelName);
        return ToolUseBlock.builder().id(callId).name(name).input(args).content(jsonArgs).build();
    }

    static String serializeArguments(Map<String, Object> args, String modelName) {
        Map<String, Object> safeArgs = args != null ? args : Map.of();
        try {
            return JSON.getMapper().writeValueAsString(safeArgs);
        } catch (JsonProcessingException e) {
            throw new GeminiInteractionsModelException(
                    "Failed to serialize FunctionCallStep arguments: " + e.getMessage(),
                    e,
                    modelName);
        }
    }

    /**
     * Converts an Interactions API {@link Usage} object to AgentScope {@link ChatUsage}, guarding
     * against double-counting when the backend reports aggregated totals alongside token subsets.
     *
     * @param usage optional SDK usage object
     * @param startTime request start time
     * @return mapped {@link ChatUsage}, or {@code null} when {@code usage} is {@code null}
     */
    public static ChatUsage toChatUsage(Usage usage, Instant startTime) {
        if (usage == null) {
            return null;
        }
        int cachedTokens = usage.totalCachedTokens().orElse(0);
        int reasoningTokens = usage.totalThoughtTokens().orElse(0);
        int toolUsePromptTokens = usage.totalToolUseTokens().orElse(0);
        int rawInput = usage.totalInputTokens().orElse(0);
        int rawOutput = usage.totalOutputTokens().orElse(0);
        int rawTotal = usage.totalTokens().orElse(0);

        int inputTokens;
        int outputTokens;
        if (rawTotal > 0 && rawInput + rawOutput == rawTotal) {
            inputTokens = rawInput;
            outputTokens = rawOutput;
        } else {
            inputTokens = rawInput + toolUsePromptTokens;
            outputTokens = rawOutput + reasoningTokens;
        }

        double elapsedSeconds =
                startTime != null
                        ? Duration.between(startTime, Instant.now()).toMillis() / 1000.0
                        : 0.0;

        return ChatUsage.builder()
                .inputTokens(inputTokens)
                .outputTokens(outputTokens)
                .cachedTokens(cachedTokens)
                .reasoningTokens(reasoningTokens)
                .toolUsePromptTokens(toolUsePromptTokens)
                .time(elapsedSeconds)
                .build();
    }

    /**
     * Maps an Interactions status value to AgentScope's normalized finish reason.
     *
     * @param statusValue status string from {@link InteractionStatus} or SSE status enums
     * @return normalized finish reason, or {@code null} if unavailable
     */
    public static String mapFinishReason(String statusValue) {
        if (statusValue == null || statusValue.isBlank()) {
            return null;
        }
        String normalized = statusValue.trim().toLowerCase(Locale.ROOT);
        switch (normalized) {
            case "completed":
                return "completed";
            case "requires_action":
                return "requires_action";
            case "cancelled":
                return "cancelled";
            case "incomplete":
            case "budget_exceeded":
            case "requires_continuation":
                return "max_tokens";
            case "failed":
                return "error";
            default:
                return normalized;
        }
    }

    static Map<String, Object> buildMetadata(
            String id,
            String status,
            String created,
            String updated,
            ServiceTier serviceTier,
            String continuationToken) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (id != null && !id.isBlank()) {
            metadata.put(GeminiInteractionsConstants.METADATA_INTERACTION_ID, id);
        }
        if (status != null && !status.isBlank()) {
            metadata.put(GeminiInteractionsConstants.METADATA_STATUS, status);
        }
        if (created != null && !created.isBlank()) {
            metadata.put(GeminiInteractionsConstants.METADATA_CREATED, created);
        }
        if (updated != null && !updated.isBlank()) {
            metadata.put(GeminiInteractionsConstants.METADATA_UPDATED, updated);
        }
        if (serviceTier != null) {
            metadata.put(GeminiInteractionsConstants.METADATA_SERVICE_TIER, serviceTier.value());
        }
        if (continuationToken != null && !continuationToken.isBlank()) {
            metadata.put(
                    GeminiInteractionsConstants.METADATA_CONTINUATION_TOKEN, continuationToken);
        }
        return metadata.isEmpty() ? Map.of() : Collections.unmodifiableMap(metadata);
    }

    private static GeminiInteractionsModelException buildFailedInteractionException(
            List<Error> errors, String modelName) {
        if (errors != null && !errors.isEmpty()) {
            Error first = errors.get(0);
            String code = first.code().orElse(null);
            String message = first.message().orElse("Interaction failed");
            return new GeminiInteractionsModelException(
                    "Gemini Interaction failed"
                            + (code != null ? " [" + code + "]" : "")
                            + ": "
                            + message,
                    null,
                    modelName,
                    null,
                    code,
                    false);
        }
        return new GeminiInteractionsModelException(
                "Gemini Interaction failed with status=failed", null, modelName, null, null, false);
    }
}
