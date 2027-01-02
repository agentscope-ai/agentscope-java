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

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.message.Msg;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.ModelExecutions;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;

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
        return new QueuedModelRequest(
                thread,
                turnId,
                callId,
                model,
                DurableJson.value(messages),
                DurableJson.value(tools),
                generationOptions(options),
                null);
    }

    QueuedModelRequest withPreview(PreviewTarget target) {
        return new QueuedModelRequest(
                thread, turnId, callId, model, messages, tools, options, target);
    }

    ModelExecutions.Key executionKey() {
        return new ModelExecutions.Key(thread, turnId, callId);
    }

    // Exclude process-local settings before Jackson visits Duration or retry callbacks.
    @JsonIgnoreProperties({
        "apiKey",
        "additionalHeaders",
        "additionalQueryParams",
        "baseUrl",
        "endpointPath",
        "executionConfig",
        "toolChoice"
    })
    private interface GenerationOnly {}

    private static final ObjectMapper GENERATION =
            new ObjectMapper()
                    .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .addMixIn(GenerateOptions.class, GenerationOnly.class);

    static JsonNode generationOptions(GenerateOptions options) {
        if (options == null) return DurableJson.value(null);
        ObjectNode fields = GENERATION.valueToTree(options);
        fields.set(
                "toolChoice",
                options.getToolChoice() == null ? null : encodeChoice(options.getToolChoice()));
        return fields;
    }

    private static JsonNode encodeChoice(ToolChoice choice) {
        var encoded = new LinkedHashMap<String, Object>();
        if (choice instanceof ToolChoice.Specific specific) {
            encoded.put("mode", "specific");
            encoded.put("name", specific.toolName());
        } else {
            String mode =
                    choice instanceof ToolChoice.None
                            ? "none"
                            : choice instanceof ToolChoice.Required ? "required" : "auto";
            encoded.put("mode", mode);
        }
        if (!choice.allowedTools().isEmpty()) {
            encoded.put("tools", choice.allowedTools());
        }
        return DurableJson.value(encoded);
    }

    /** Restore the prepared generation options with the Worker process's own connection settings. */
    public GenerateOptions decodeOptions() {
        if (options == null || options.isNull()) return GenerateOptions.builder().build();
        var fields = (ObjectNode) options.deepCopy();
        var choice = fields.remove("toolChoice");
        var decoded = JsonUtils.getJsonCodec().convertValue(fields, GenerateOptions.class);
        if (choice == null || choice.isNull()) return decoded;
        var toolsNode = choice.get("tools");
        List<String> allowedTools =
                toolsNode == null || toolsNode.isNull()
                        ? List.of()
                        : Arrays.asList(GENERATION.convertValue(toolsNode, String[].class));
        ToolChoice value =
                switch (choice.path("mode").asText()) {
                    case "auto" -> new ToolChoice.Auto(allowedTools);
                    case "none" -> new ToolChoice.None(allowedTools);
                    case "required" -> new ToolChoice.Required(allowedTools);
                    case "specific" ->
                            new ToolChoice.Specific(choice.path("name").asText(), allowedTools);
                    default -> throw new IllegalArgumentException("Unsupported queued tool choice");
                };
        return GenerateOptions.mergeOptions(
                GenerateOptions.builder().toolChoice(value).build(), decoded);
    }
}
