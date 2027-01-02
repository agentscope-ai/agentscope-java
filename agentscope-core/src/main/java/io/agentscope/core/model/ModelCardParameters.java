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

import io.agentscope.core.credential.ModelCard;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Synthesize presentation metadata and map supported defaults without changing user options. */
final class ModelCardParameters {

    private static final Set<String> THINKING =
            Set.of(
                    "thinking_enable",
                    "thinking_budget",
                    "thinking_mode",
                    "thinking_display",
                    "thinking_level",
                    "reasoning_effort");

    private static final Map<String, Map<String, Object>> PARAMETERS =
            Map.ofEntries(
                    Map.entry("max_tokens", Map.of("type", "integer", "minimum", 1)),
                    Map.entry("max_completion_tokens", Map.of("type", "integer", "minimum", 1)),
                    Map.entry("temperature", Map.of("type", "number", "minimum", 0, "maximum", 2)),
                    Map.entry("top_p", Map.of("type", "number", "minimum", 0, "maximum", 1)),
                    Map.entry("top_k", Map.of("type", "integer", "minimum", 0)),
                    Map.entry(
                            "frequency_penalty",
                            Map.of("type", "number", "minimum", -2, "maximum", 2)),
                    Map.entry(
                            "presence_penalty",
                            Map.of("type", "number", "minimum", -2, "maximum", 2)),
                    Map.entry("seed", Map.of("type", "integer")),
                    Map.entry("parallel_tool_calls", Map.of("type", "boolean")),
                    Map.entry("thinking_enable", Map.of("type", "boolean")),
                    Map.entry("thinking_budget", Map.of("type", "integer", "minimum", 0)),
                    Map.entry(
                            "thinking_mode",
                            Map.of(
                                    "type",
                                    "string",
                                    "enum",
                                    List.of("adaptive", "enabled", "disabled"))),
                    Map.entry(
                            "thinking_display",
                            Map.of("type", "string", "enum", List.of("summarized", "omitted"))),
                    Map.entry(
                            "thinking_level",
                            Map.of(
                                    "type",
                                    "string",
                                    "enum",
                                    List.of("minimal", "low", "medium", "high"))),
                    Map.entry("reasoning_effort", Map.of("type", "string")),
                    Map.entry("voice", Map.of("type", "string")));

    private ModelCardParameters() {}

    private static Map<String, Object> providerSchema(String providerId) {
        List<String> names =
                switch (providerId) {
                    case "anthropic" ->
                            List.of(
                                    "max_tokens",
                                    "thinking_enable",
                                    "thinking_budget",
                                    "thinking_mode",
                                    "thinking_display",
                                    "reasoning_effort");
                    case "dashscope" ->
                            List.of(
                                    "max_tokens",
                                    "temperature",
                                    "top_p",
                                    "top_k",
                                    "thinking_enable",
                                    "thinking_budget",
                                    "parallel_tool_calls",
                                    "voice");
                    case "gemini" ->
                            List.of(
                                    "max_tokens",
                                    "temperature",
                                    "top_p",
                                    "top_k",
                                    "seed",
                                    "frequency_penalty",
                                    "presence_penalty",
                                    "thinking_enable",
                                    "thinking_budget",
                                    "thinking_level");
                    case "openai" ->
                            List.of(
                                    "max_tokens",
                                    "max_completion_tokens",
                                    "temperature",
                                    "top_p",
                                    "frequency_penalty",
                                    "presence_penalty",
                                    "seed",
                                    "parallel_tool_calls",
                                    "thinking_enable",
                                    "reasoning_effort",
                                    "voice");
                    case "openai-official" ->
                            List.of(
                                    "max_tokens",
                                    "max_completion_tokens",
                                    "temperature",
                                    "top_p",
                                    "parallel_tool_calls",
                                    "thinking_enable",
                                    "reasoning_effort");
                    case "deepseek", "kimi", "glm", "volcengine", "xai" ->
                            List.of(
                                    "max_tokens",
                                    "temperature",
                                    "top_p",
                                    "thinking_enable",
                                    "reasoning_effort");
                    case "minimax" -> List.of("max_tokens", "thinking_enable");
                    case "ollama" ->
                            List.of(
                                    "max_tokens",
                                    "temperature",
                                    "top_p",
                                    "top_k",
                                    "seed",
                                    "frequency_penalty",
                                    "presence_penalty",
                                    "thinking_enable");
                    default -> List.of("max_tokens");
                };
        Map<String, Object> properties = new LinkedHashMap<>();
        names.forEach(name -> properties.put(name, PARAMETERS.get(name)));
        if ("openai-official".equals(providerId) || "openai".equals(providerId)) {
            properties.put(
                    "reasoning_effort",
                    Map.of(
                            "type",
                            "string",
                            "enum",
                            List.of("none", "minimal", "low", "medium", "high", "xhigh")));
        } else if ("anthropic".equals(providerId)) {
            properties.put(
                    "reasoning_effort",
                    Map.of(
                            "type",
                            "string",
                            "enum",
                            List.of("low", "medium", "high", "xhigh", "max")));
            properties.put("thinking_budget", Map.of("type", "integer", "minimum", 1024));
        }
        return Map.of("type", "object", "properties", properties);
    }

    static ModelCard synthesize(String providerId, ModelCard card, Map<String, Object> spiSchema) {
        Map<String, Object> base =
                card.parameterSchema() != null
                        ? card.parameterSchema()
                        : spiSchema.isEmpty() ? providerSchema(providerId) : spiSchema;
        Map<String, Object> properties = object(base.get("properties"));
        properties.putIfAbsent(
                "max_continuations",
                Map.of(
                        "type",
                        "integer",
                        "minimum",
                        0,
                        "default",
                        0,
                        "title",
                        "Max Continuations"));

        List<String> outputs = card.outputTypes() != null ? card.outputTypes() : List.of();
        if (!outputs.contains("application/x-thinking")) {
            THINKING.forEach(properties::remove);
        }
        if (outputs.stream().noneMatch(type -> type.startsWith("audio/"))) {
            properties.remove("voice");
        }
        if (card.parametersOverrides() != null) {
            card.parametersOverrides()
                    .forEach(
                            (name, override) -> {
                                if (override == null
                                        || Boolean.TRUE.equals(object(override).get("hidden"))) {
                                    properties.remove(name);
                                } else if (override instanceof Map<?, ?>
                                        && properties.get(name) instanceof Map<?, ?>) {
                                    Map<String, Object> merged = object(properties.get(name));
                                    merged.putAll(object(override));
                                    properties.put(name, merged);
                                }
                            });
        }
        if (properties.get("max_tokens") instanceof Map<?, ?> && card.outputSize() != null) {
            Map<String, Object> limit = object(properties.get("max_tokens"));
            Number existing = number(limit.get("maximum"));
            limit.put(
                    "maximum",
                    existing != null && existing.doubleValue() < card.outputSize()
                            ? existing
                            : card.outputSize());
            properties.put("max_tokens", limit);
        }
        List<String> required =
                base.get("required") instanceof List<?> values
                        ? values.stream()
                                .filter(String.class::isInstance)
                                .map(String.class::cast)
                                .filter(properties::containsKey)
                                .distinct()
                                .toList()
                        : List.of();

        // Keep provider $defs and other keywords so retained properties can resolve local refs.
        Map<String, Object> schema = new LinkedHashMap<>(base);
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);
        return new ModelCard(
                card.modelName(),
                card.displayName(),
                card.contextSize(),
                card.label(),
                card.status(),
                card.deprecatedAt(),
                card.releaseDate(),
                card.inputTypes(),
                card.outputTypes(),
                card.outputSize(),
                schema,
                card.parametersOverrides());
    }

    static Object defaultValue(ModelCard card, String name) {
        if (card == null || card.parameterSchema() == null || card.parametersOverrides() == null) {
            return null;
        }
        var properties = object(card.parameterSchema().get("properties"));
        if (!properties.containsKey(name)) {
            return null;
        }
        var override = object(card.parametersOverrides().get(name));
        Object value = override.get("default");
        Map<String, Object> schema = object(properties.get(name));
        if (value == null
                || schema.get("enum") instanceof List<?> allowed && !allowed.contains(value)) {
            return null;
        }
        if (value instanceof Number numeric) {
            Number min = number(schema.get("minimum"));
            Number max = number(schema.get("maximum"));
            if (!Double.isFinite(numeric.doubleValue())
                    || min != null && numeric.doubleValue() < min.doubleValue()
                    || max != null && numeric.doubleValue() > max.doubleValue()) {
                return null;
            }
        }
        return value;
    }

    static GenerateOptions runtimeDefaults(
            ModelCard card,
            String provider,
            GenerateOptions explicit,
            boolean allowThinkingBudget) {
        if (card == null
                || card.parametersOverrides() == null
                || card.parametersOverrides().isEmpty()) {
            return null;
        }
        Map<String, Object> body = explicit == null ? Map.of() : explicit.getAdditionalBodyParams();
        GenerateOptions.Builder defaults = GenerateOptions.builder();
        if (!body.containsKey("max_tokens")
                && !body.containsKey("num_predict")
                && !body.containsKey("max_output_tokens")
                && !body.containsKey("max_completion_tokens")) {
            defaults.maxTokens(asInt(defaultValue(card, "max_tokens")));
            defaults.maxCompletionTokens(asInt(defaultValue(card, "max_completion_tokens")));
        }
        if (!body.containsKey("temperature")) {
            defaults.temperature(asDouble(defaultValue(card, "temperature")));
        }
        if (!body.containsKey("top_p")) {
            defaults.topP(asDouble(defaultValue(card, "top_p")));
        }
        if (!body.containsKey("top_k")) {
            defaults.topK(asInt(defaultValue(card, "top_k")));
        }
        if (!body.containsKey("presence_penalty")) {
            defaults.presencePenalty(asDouble(defaultValue(card, "presence_penalty")));
        }
        if (!body.containsKey("frequency_penalty")) {
            defaults.frequencyPenalty(asDouble(defaultValue(card, "frequency_penalty")));
        }
        if (!body.containsKey("seed")) {
            defaults.seed(asLong(defaultValue(card, "seed")));
        }
        if (!body.containsKey("parallel_tool_calls")) {
            defaults.parallelToolCalls(asBoolean(defaultValue(card, "parallel_tool_calls")));
        }
        Boolean think = asBoolean(defaultValue(card, "thinking_enable"));
        Integer budget = asInt(defaultValue(card, "thinking_budget"));
        String effort = asString(defaultValue(card, "reasoning_effort"));
        String voice = asString(defaultValue(card, "voice"));

        switch (provider) {
            case "anthropic" -> {
                applyAnthropicDefaults(defaults, card, explicit, body, think, budget, effort);
            }
            case "gemini" -> {
                // These are the public GenerateOptions already consumed by Gemini.
                defaults.includeThoughts(think);
                defaults.thinkingBudget(budget);
                defaults.reasoningEffort(asString(defaultValue(card, "thinking_level")));
            }
            case "dashscope" -> {
                // The builder's explicit enableThinking takes precedence, including false.
                if (allowThinkingBudget && !body.containsKey("thinking_budget")) {
                    defaults.thinkingBudget(budget);
                }
                if (voice != null && !body.containsKey("voice")) {
                    defaults.additionalBodyParam("voice", voice);
                }
            }
            case "ollama" -> {
                if (think != null
                        && !body.containsKey("think")
                        && (explicit == null || explicit.getThinkingBudget() == null)) {
                    defaults.additionalBodyParam("think", think);
                }
            }
            case "openai", "openai-official" -> {
                if (!body.containsKey("reasoning_effort")) {
                    String value = Boolean.FALSE.equals(think) ? "none" : effort;
                    if (value != null
                            && List.of("none", "minimal", "low", "medium", "high", "xhigh")
                                    .contains(value)) {
                        defaults.reasoningEffort(value);
                    }
                }
                if ("openai".equals(provider)
                        && voice != null
                        && !body.containsKey("modalities")
                        && !body.containsKey("audio")) {
                    defaults.additionalBodyParam("modalities", List.of("text", "audio"));
                    defaults.additionalBodyParam("audio", Map.of("voice", voice, "format", "wav"));
                }
            }
            case "deepseek", "kimi", "glm", "minimax", "volcengine" -> {
                if (!body.containsKey("reasoning_effort")) {
                    defaults.reasoningEffort(effort);
                }
                if (think != null && !body.containsKey("thinking")) {
                    defaults.additionalBodyParam(
                            "thinking", Map.of("type", think ? "enabled" : "disabled"));
                }
            }
            default -> {
                if (!body.containsKey("reasoning_effort")) {
                    defaults.reasoningEffort(effort);
                }
            }
        }
        return defaults.build();
    }

    private static void applyAnthropicDefaults(
            GenerateOptions.Builder defaults,
            ModelCard card,
            GenerateOptions explicit,
            Map<String, Object> body,
            Boolean think,
            Integer budget,
            String effort) {
        if (!body.containsKey("output_config") && effort != null) {
            String userEffort = explicit != null ? explicit.getReasoningEffort() : null;
            defaults.additionalBodyParam(
                    "output_config", Map.of("effort", userEffort == null ? effort : userEffort));
        }
        if (body.containsKey("thinking")) {
            return;
        }
        String mode = asString(defaultValue(card, "thinking_mode"));
        String display = asString(defaultValue(card, "thinking_display"));
        Integer userBudget = explicit != null ? explicit.getThinkingBudget() : null;
        Boolean userThinking = explicit != null ? explicit.getIncludeThoughts() : null;
        if (mode == null && think == null && budget == null && display == null) {
            return;
        }
        if (Boolean.FALSE.equals(userThinking)) {
            mode = "disabled";
        } else if (userBudget != null || Boolean.TRUE.equals(userThinking)) {
            mode = "enabled";
        } else if (mode == null) {
            mode = Boolean.FALSE.equals(think) ? "disabled" : "enabled";
        }
        Map<String, Object> thinking = new LinkedHashMap<>();
        thinking.put("type", mode);
        if ("enabled".equals(mode)) {
            Integer resolvedBudget = userBudget == null ? budget : userBudget;
            // A manual mode without a valid budget cannot form a request. Leave it unset.
            if (resolvedBudget == null || resolvedBudget < 1024) {
                return;
            }
            thinking.put("budget_tokens", resolvedBudget);
        }
        if (display != null && !"disabled".equals(mode)) {
            thinking.put("display", display);
        }
        defaults.additionalBodyParam("thinking", thinking);
    }

    private static Map<String, Object> object(Object value) {
        Map<String, Object> map = new LinkedHashMap<>();
        if (value instanceof Map<?, ?> entries) {
            entries.forEach(
                    (key, item) -> {
                        if (key instanceof String name) {
                            map.put(name, item);
                        }
                    });
        }
        return map;
    }

    private static Number number(Object value) {
        return value instanceof Number n ? n : null;
    }

    private static Double asDouble(Object value) {
        return value instanceof Number n && Double.isFinite(n.doubleValue())
                ? n.doubleValue()
                : null;
    }

    private static Integer asInt(Object value) {
        Long number = asLong(value);
        return number != null && number >= Integer.MIN_VALUE && number <= Integer.MAX_VALUE
                ? number.intValue()
                : null;
    }

    private static Long asLong(Object value) {
        try {
            return value instanceof Number n ? new BigDecimal(n.toString()).longValueExact() : null;
        } catch (ArithmeticException | NumberFormatException e) {
            return null;
        }
    }

    private static Boolean asBoolean(Object value) {
        return value instanceof Boolean b ? b : null;
    }

    private static String asString(Object value) {
        return value instanceof String s && !s.isBlank() ? s : null;
    }
}
