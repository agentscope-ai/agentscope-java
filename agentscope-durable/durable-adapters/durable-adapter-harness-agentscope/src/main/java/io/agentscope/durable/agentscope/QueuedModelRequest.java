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
package io.agentscope.durable.agentscope;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.message.Msg;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.ModelExecutions;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/** Immutable model request admitted by the fenced Model Worker ledger. */
public record QueuedModelRequest(
        ThreadKey thread,
        String turnId,
        String callId,
        String model,
        JsonNode messages,
        JsonNode tools,
        JsonNode options,
        PreviewTarget preview) {
    /** Authorized destination for ephemeral presentation only. */
    public record PreviewTarget(
            String messageId, String runId, String stepId, long attempt, boolean thinking) {}

    static QueuedModelRequest prepare(
            ThreadKey thread,
            String turnId,
            String callId,
            String model,
            List<Msg> messages,
            List<ToolSchema> tools,
            GenerateOptions options) {
        var generation = nativeOptions(options);
        if (generation instanceof ObjectNode fields) {
            fields.remove(
                    List.of(
                            "apiKey",
                            "additionalHeaders",
                            "additionalQueryParams",
                            "baseUrl",
                            "endpointPath",
                            "executionConfig"));
            if (options.getToolChoice() != null)
                fields.set("toolChoice", encodeChoice(options.getToolChoice()));
        }
        return new QueuedModelRequest(
                thread,
                turnId,
                callId,
                model,
                DurableJson.value(messages),
                DurableJson.value(tools),
                generation,
                null);
    }

    /**
     * Options the plain durable mapper already accepts keep its representation exactly, so
     * request hashes recorded before this fix still match. {@code ExecutionConfig} only needs
     * help when it carries {@code java.time} values: a config holding just numbers and a
     * {@code Predicate} (which the mapper already drops) serializes on its own, and rewriting it
     * would change hashes already stored in turn journals.
     */
    static JsonNode nativeOptions(GenerateOptions options) {
        // 辅助模型调用（如记忆摘要）不带 options；保持 DurableJson.value(null) 原有的 null 表示。
        var executionConfig = options == null ? null : options.getExecutionConfig();
        if (executionConfig == null || !carriesDuration(executionConfig))
            return DurableJson.value(options);
        // mergeOptions 无法把 executionConfig 置空：ExecutionConfig.mergeConfigs 在 fallback
        // 为 null 时直接返回 primary，所以这里逐字段重建一份不含 executionConfig 的副本。
        var without =
                GenerateOptions.builder()
                        .apiKey(options.getApiKey())
                        .baseUrl(options.getBaseUrl())
                        .endpointPath(options.getEndpointPath())
                        .modelName(options.getModelName())
                        .stream(options.getStream())
                        .temperature(options.getTemperature())
                        .topP(options.getTopP())
                        .maxTokens(options.getMaxTokens())
                        .maxCompletionTokens(options.getMaxCompletionTokens())
                        .frequencyPenalty(options.getFrequencyPenalty())
                        .presencePenalty(options.getPresencePenalty())
                        .thinkingBudget(options.getThinkingBudget())
                        .reasoningEffort(options.getReasoningEffort())
                        .includeThoughts(options.getIncludeThoughts())
                        .toolChoice(options.getToolChoice())
                        .topK(options.getTopK())
                        .seed(options.getSeed())
                        .cacheControl(options.getCacheControl())
                        .parallelToolCalls(options.getParallelToolCalls())
                        .responseFormat(options.getResponseFormat())
                        .additionalHeaders(options.getAdditionalHeaders())
                        .additionalBodyParams(options.getAdditionalBodyParams())
                        .additionalQueryParams(options.getAdditionalQueryParams())
                        .build();
        var fields = (ObjectNode) DurableJson.value(without);
        fields.set("executionConfig", encodeExecutionConfig(executionConfig));
        return fields;
    }

    private static boolean carriesDuration(ExecutionConfig config) {
        return config.getTimeout() != null
                || config.getInitialBackoff() != null
                || config.getMaxBackoff() != null;
    }

    /** Fixed layout for the only options field the durable mapper cannot encode. */
    private static JsonNode encodeExecutionConfig(ExecutionConfig config) {
        return DurableJson.value(
                Map.of(
                        "timeout", duration(config.getTimeout()),
                        "maxAttempts", value(config.getMaxAttempts()),
                        "initialBackoff", duration(config.getInitialBackoff()),
                        "maxBackoff", duration(config.getMaxBackoff()),
                        "backoffMultiplier", value(config.getBackoffMultiplier()),
                        "retryOn",
                                config.getRetryOn() == ExecutionConfig.RETRYABLE_ERRORS
                                        ? "retryable-errors"
                                        : config.getRetryOn() != null ? "custom" : "none"));
    }

    private static Object duration(Duration value) {
        return value == null ? "none" : value.toString();
    }

    private static Object value(Object value) {
        return value == null ? "none" : value;
    }

    QueuedModelRequest withPreview(PreviewTarget target) {
        return new QueuedModelRequest(
                thread, turnId, callId, model, messages, tools, options, target);
    }

    ModelExecutions.Key executionKey() {
        return new ModelExecutions.Key(thread, turnId, callId);
    }

    private static JsonNode encodeChoice(ToolChoice choice) {
        if (choice instanceof ToolChoice.Specific specific)
            return DurableJson.value(Map.of("mode", "specific", "name", specific.toolName()));
        String mode =
                choice instanceof ToolChoice.None
                        ? "none"
                        : choice instanceof ToolChoice.Required ? "required" : "auto";
        return DurableJson.value(Map.of("mode", mode));
    }

    /** Restore the prepared generation options with the Worker process's own connection settings. */
    public GenerateOptions decodeOptions() {
        if (options == null || options.isNull()) return GenerateOptions.builder().build();
        var fields = (ObjectNode) options.deepCopy();
        var choice = fields.remove("toolChoice");
        var decoded = JsonUtils.getJsonCodec().convertValue(fields, GenerateOptions.class);
        if (choice == null || choice.isNull()) return decoded;
        ToolChoice value =
                switch (choice.path("mode").asText()) {
                    case "auto" -> new ToolChoice.Auto();
                    case "none" -> new ToolChoice.None();
                    case "required" -> new ToolChoice.Required();
                    case "specific" -> new ToolChoice.Specific(choice.path("name").asText());
                    default -> throw new IllegalArgumentException("Unsupported queued tool choice");
                };
        return GenerateOptions.mergeOptions(
                GenerateOptions.builder().toolChoice(value).build(), decoded);
    }
}
