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

package io.agentscope.extensions.durable.sandbox;

import io.agentscope.durable.DurableJson;
import io.agentscope.durable.ToolBinding;
import java.util.List;
import java.util.Map;

/** Operations implemented by the durable Sandbox runner, with their model-facing input schemas. */
public enum SandboxOperation {
    EXEC(
            "sandbox.exec",
            Map.of(
                    "command",
                    stringType(),
                    "timeout_seconds",
                    Map.of("type", "integer", "minimum", 1, "maximum", 86400)),
            List.of("command")),
    UPLOAD(
            "fs.upload",
            Map.of(
                    "path",
                    stringType(),
                    "content",
                    Map.of("type", "string", "description", "Base64-encoded file contents")),
            List.of("path", "content")),
    DOWNLOAD("fs.download", Map.of("path", stringType()), List.of("path")),
    PUBLISH("artifact.publish", Map.of("path", stringType()), List.of("path"));

    private final String operation;
    private final Map<String, Object> parameters;

    SandboxOperation(String operation, Map<String, ?> properties, List<String> required) {
        this.operation = operation;
        this.parameters =
                Map.of(
                        "type",
                        "object",
                        "properties",
                        properties,
                        "required",
                        required,
                        "additionalProperties",
                        false);
    }

    private static Map<String, String> stringType() {
        return Map.of("type", "string");
    }

    public ToolBinding bind(String name, String version, String route, String description) {
        return new ToolBinding(
                name,
                version,
                route,
                DurableJson.value(
                        Map.of("name", name, "description", description, "parameters", parameters)),
                DurableJson.value(Map.of("kind", "sandbox", "operation", operation)));
    }

    static String operation(ToolBinding binding) {
        var target = binding.target();
        if ("sandbox".equals(target.path("kind").asText())) {
            for (var value : values()) {
                if (value.operation.equals(target.path("operation").textValue()))
                    return value.operation;
            }
        }
        throw new IllegalArgumentException(
                "Expected a supported Sandbox operation: " + binding.name());
    }
}
