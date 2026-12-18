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
package io.agentscope.core.tool;

import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.model.ToolSchema;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import reactor.core.publisher.Mono;

/**
 * An external tool implementation that only contains schema definition without execution logic.
 *
 * <p>This class is used for registering external tools that will be executed outside the framework.
 * When a model returns a call to a SchemaOnlyTool, Toolkit surfaces the call as a pending
 * {@link ToolResultBlock}, then the agent returns a suspended message to the user.
 *
 * <p>The {@link #callAsync(ToolCallParam)} method still throws a {@link ToolSuspendException}
 * for direct invocations outside the Toolkit execution path.
 *
 * <p>Example usage:
 * <pre>{@code
 * ToolSchema schema = ToolSchema.builder()
 *     .name("query_database")
 *     .description("Query external database")
 *     .parameters(Map.of(
 *         "type", "object",
 *         "properties", Map.of("sql", Map.of("type", "string")),
 *         "required", List.of("sql")
 *     ))
 *     .build();
 *
 * toolkit.registerSchema(schema);
 * // Or: toolkit.registerAgentTool(new SchemaOnlyTool(schema));
 * }</pre>
 *
 * @see ToolSchema
 * @see Toolkit#registerSchema(ToolSchema)
 * @see Toolkit#isExternalTool(String)
 */
public class SchemaOnlyTool extends ToolBase {

    private final Boolean strict;
    private final Boolean deferLoading;
    private final Map<String, Object> outputSchema;

    /**
     * Creates a new SchemaOnlyTool from a ToolSchema.
     *
     * @param schema The tool schema containing name, description, parameters, strict mode, and
     *     deferred loading configuration
     * @throws NullPointerException if schema is null
     */
    public SchemaOnlyTool(ToolSchema schema) {
        this(
                Objects.requireNonNull(schema, "schema cannot be null").getName(),
                schema.getDescription(),
                schema.getParameters(),
                schema.getStrict(),
                schema.getDeferLoading(),
                schema.getOutputSchema());
    }

    /**
     * Creates a new SchemaOnlyTool with the specified name, description, and parameters.
     *
     * <p>Strict mode is set to null (unspecified).
     *
     * @param name The tool name
     * @param description The tool description
     * @param parameters The tool parameters schema
     * @throws NullPointerException if name or description is null
     */
    public SchemaOnlyTool(String name, String description, Map<String, Object> parameters) {
        this(name, description, parameters, null);
    }

    /**
     * Creates a new SchemaOnlyTool with the specified name, description, parameters, and strict
     * mode configuration.
     *
     * <p>The parameters map is defensively copied to prevent external mutations from affecting
     * the tool's internal state.
     *
     * @param name The tool name
     * @param description The tool description
     * @param parameters The tool parameters schema
     * @param strict Whether the tool should use strict schema validation (null if unspecified)
     * @param deferLoading Whether to defer loading this tool's schema until tool search (null if
     *     unspecified)
     * @throws NullPointerException if name or description is null
     */
    public SchemaOnlyTool(
            String name,
            String description,
            Map<String, Object> parameters,
            Boolean strict,
            Boolean deferLoading) {
        this(name, description, parameters, strict, deferLoading, null);
    }

    /**
     * Creates a new SchemaOnlyTool with the specified name, description, parameters, strict mode,
     * deferred loading, and output schema.
     *
     * <p>The parameters and output schema maps are defensively copied to prevent external
     * mutations from affecting the tool's internal state.
     *
     * @param name The tool name
     * @param description The tool description
     * @param parameters The tool parameters schema
     * @param strict Whether the tool should use strict schema validation (null if unspecified)
     * @param deferLoading Whether to defer loading this tool's schema until tool search (null if
     *     unspecified)
     * @param outputSchema The structured output schema the tool declares, if any
     * @throws NullPointerException if name or description is null
     */
    public SchemaOnlyTool(
            String name,
            String description,
            Map<String, Object> parameters,
            Boolean strict,
            Boolean deferLoading,
            Map<String, Object> outputSchema) {
        super(
                ToolBase.builder()
                        .name(Objects.requireNonNull(name, "name cannot be null"))
                        .description(
                                Objects.requireNonNull(description, "description cannot be null"))
                        .inputSchema(
                                parameters != null
                                        ? Collections.unmodifiableMap(
                                                new LinkedHashMap<>(parameters))
                                        : Collections.emptyMap())
                        .externalTool(true)
                        .readOnly(false)
                        .concurrencySafe(true));
        this.strict = strict;
        this.deferLoading = deferLoading;
        this.outputSchema =
                outputSchema != null
                        ? Collections.unmodifiableMap(new HashMap<>(outputSchema))
                        : null;
    }

    /**
     * Creates a new SchemaOnlyTool with the specified name, description, parameters, and strict
     * mode configuration.
     *
     * <p>Deferred loading is set to null (unspecified).
     *
     * @param name The tool name
     * @param description The tool description
     * @param parameters The tool parameters schema
     * @param strict Whether the tool should use strict schema validation (null if unspecified)
     * @throws NullPointerException if name or description is null
     */
    public SchemaOnlyTool(
            String name, String description, Map<String, Object> parameters, Boolean strict) {
        this(name, description, parameters, strict, null);
    }

    @Override
    public Boolean getStrict() {
        return strict;
    }

    @Override
    public Boolean getDeferLoading() {
        return deferLoading;
    }

    @Override
    public Map<String, Object> getOutputSchema() {
        return outputSchema;
    }

    /**
     * Throws a ToolSuspendException to signal that this tool requires external execution.
     *
     * <p>Toolkit execution short-circuits external tools before invoking this method. Direct
     * invocations keep the same suspension signal.
     *
     * @param param The tool call parameters (ignored)
     * @return Never returns normally
     * @throws ToolSuspendException always, to signal external execution is required
     */
    @Override
    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        return Mono.error(new ToolSuspendException());
    }
}
