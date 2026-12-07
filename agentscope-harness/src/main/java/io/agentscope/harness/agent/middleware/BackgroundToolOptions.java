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
package io.agentscope.harness.agent.middleware;

import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.util.JsonUtils;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Model-facing execution controls shared by standalone and Durable tool dispatch. */
public final class BackgroundToolOptions {
    private BackgroundToolOptions() {}

    public static boolean specified(Map<String, Object> input) {
        return input.containsKey("background") || input.containsKey("wake_on_completion");
    }

    public static boolean valid(Map<String, Object> input) {
        return (input.get("background") == null || input.get("background") instanceof Boolean)
                && (input.get("wake_on_completion") == null
                        || input.get("wake_on_completion") instanceof Boolean);
    }

    public static ToolUseBlock businessCall(ToolUseBlock call, Map<String, Object> metadata) {
        var input = new LinkedHashMap<>(call.getInput());
        input.remove("background");
        input.remove("wake_on_completion");
        return new ToolUseBlock(
                call.getId(),
                call.getName(),
                input,
                JsonUtils.getJsonCodec().toJson(input),
                metadata,
                call.getState());
    }

    public static ToolSchema schema(ToolSchema tool) {
        return ToolSchema.builder()
                .name(tool.getName())
                .description(tool.getDescription())
                .parameters(parameters(tool.getParameters(), tool.getStrict()))
                .strict(tool.getStrict())
                .outputSchema(tool.getOutputSchema())
                .deferLoading(tool.getDeferLoading())
                .toolSearch(tool.isToolSearch())
                .build();
    }

    public static Map<String, Object> parameters(Map<String, Object> source, Boolean strict) {
        if (!"object".equals(source.get("type")))
            throw new IllegalArgumentException("Background tools require object parameters");
        var parameters = new LinkedHashMap<>(source);
        var properties = new LinkedHashMap<String, Object>();
        if (source.get("properties") instanceof Map<?, ?> existing)
            existing.forEach((name, field) -> properties.put((String) name, field));
        if (specified(properties))
            throw new IllegalArgumentException(
                    "Tool already defines a background execution parameter");
        Object type = Boolean.TRUE.equals(strict) ? List.of("boolean", "null") : "boolean";
        properties.put(
                "background",
                Map.of(
                        "type",
                        type,
                        "description",
                        "Set true to start this call in the background and receive a task ID"
                                + " immediately. Default false."));
        properties.put(
                "wake_on_completion",
                Map.of(
                        "type",
                        type,
                        "description",
                        "For background calls, request an idle parent turn after completion."
                                + " Default true. Set false to collect the result later."));
        parameters.put("properties", properties);
        if (Boolean.TRUE.equals(strict)) {
            var required = new ArrayList<Object>();
            if (source.get("required") instanceof List<?> list) required.addAll(list);
            required.add("background");
            required.add("wake_on_completion");
            parameters.put("required", required);
        }
        return parameters;
    }
}
