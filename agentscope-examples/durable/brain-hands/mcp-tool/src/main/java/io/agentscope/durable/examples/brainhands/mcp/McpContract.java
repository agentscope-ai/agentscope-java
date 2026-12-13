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
package io.agentscope.durable.examples.brainhands.mcp;

import io.agentscope.durable.DurableJson;
import io.agentscope.durable.ToolBinding;
import io.agentscope.extensions.durable.mcp.McpExecutor;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Descriptor frozen from the server's tools/list response at deployment. */
final class McpContract {
    static final ToolBinding SERVICE_STATUS = serviceStatus();

    private McpContract() {}

    private static ToolBinding serviceStatus() {
        try (var input =
                Objects.requireNonNull(
                        McpContract.class.getResourceAsStream("/get_service_status.json"))) {
            var descriptor =
                    DurableJson.convert(
                            DurableJson.parse(
                                    new String(input.readAllBytes(), StandardCharsets.UTF_8)),
                            McpSchema.Tool.class);
            return McpExecutor.binding(
                    "service_status",
                    "v1",
                    "hands",
                    DurableJson.value(Map.of("name", "service-directory")),
                    descriptor,
                    List.of(descriptor));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
