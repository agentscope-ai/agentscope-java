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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ToolSchema;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;

/**
 * Unit tests for SchemaOnlyTool.
 *
 * <p>Tests verify that SchemaOnlyTool correctly implements AgentTool interface and throws
 * appropriate exception when callAsync is invoked.
 */
@Tag("unit")
@DisplayName("SchemaOnlyTool Unit Tests")
class SchemaOnlyToolTest {

    private ToolSchema testSchema;
    private SchemaOnlyTool schemaOnlyTool;

    @BeforeEach
    void setUp() {
        testSchema =
                ToolSchema.builder()
                        .name("query_database")
                        .description("Query an external database")
                        .parameters(
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        Map.of("sql", Map.of("type", "string")),
                                        "required",
                                        List.of("sql")))
                        .strict(true)
                        .build();
        schemaOnlyTool = new SchemaOnlyTool(testSchema);
    }

    @Test
    @DisplayName("Should create SchemaOnlyTool from ToolSchema")
    void testCreateFromToolSchema() {
        assertNotNull(schemaOnlyTool);
        assertEquals("query_database", schemaOnlyTool.getName());
        assertEquals("Query an external database", schemaOnlyTool.getDescription());
        assertNotNull(schemaOnlyTool.getParameters());
        assertEquals("object", schemaOnlyTool.getParameters().get("type"));
        assertEquals(Boolean.TRUE, schemaOnlyTool.getStrict());
    }

    @Test
    @DisplayName("Should preserve deferLoading when creating from ToolSchema")
    void testDeferLoadingPreservedFromToolSchema() {
        ToolSchema deferredSchema =
                ToolSchema.builder()
                        .name("deferred_query_database")
                        .description("Query an external database")
                        .parameters(Map.of("type", "object"))
                        .deferLoading(true)
                        .build();

        SchemaOnlyTool tool = new SchemaOnlyTool(deferredSchema);
        assertEquals(Boolean.TRUE, tool.getDeferLoading());
    }

    @Test
    @DisplayName("Should preserve outputSchema when creating from ToolSchema")
    void testOutputSchemaPreservedFromToolSchema() {
        Map<String, Object> outputSchema =
                Map.of("type", "object", "properties", Map.of("answer", Map.of("type", "string")));
        ToolSchema schemaWithOutput =
                ToolSchema.builder()
                        .name("external_lookup")
                        .description("Look something up externally")
                        .parameters(Map.of("type", "object", "properties", Map.of()))
                        .outputSchema(outputSchema)
                        .build();

        SchemaOnlyTool tool = new SchemaOnlyTool(schemaWithOutput);

        assertEquals(outputSchema, tool.getOutputSchema());
    }

    @Test
    @DisplayName("Should keep the declared outputSchema through Toolkit.getToolSchemas")
    void testOutputSchemaSurvivesToolkitRegistration() {
        Map<String, Object> outputSchema =
                Map.of("type", "object", "properties", Map.of("answer", Map.of("type", "string")));
        ToolSchema schema =
                ToolSchema.builder()
                        .name("external_lookup")
                        .description("Look something up externally")
                        .parameters(Map.of("type", "object", "properties", Map.of()))
                        .outputSchema(outputSchema)
                        .build();
        Toolkit toolkit = new Toolkit();

        toolkit.registerSchema(schema);

        assertEquals(
                outputSchema,
                toolkit.getToolSchemas().stream()
                        .filter(exposed -> "external_lookup".equals(exposed.getName()))
                        .findFirst()
                        .orElseThrow()
                        .getOutputSchema());
    }

    @Test
    @DisplayName("Should create SchemaOnlyTool with name, description, parameters")
    void testCreateWithParameters() {
        Map<String, Object> params =
                Map.of("type", "object", "properties", Map.of("id", Map.of("type", "integer")));

        SchemaOnlyTool tool = new SchemaOnlyTool("get_user", "Get user by ID", params);

        assertEquals("get_user", tool.getName());
        assertEquals("Get user by ID", tool.getDescription());
        assertEquals(params, tool.getParameters());
        assertNull(tool.getStrict());
    }

    @Test
    @DisplayName("Should throw NullPointerException when schema is null")
    void testNullSchema() {
        assertThrows(NullPointerException.class, () -> new SchemaOnlyTool((ToolSchema) null));
    }

    @Test
    @DisplayName("Should throw NullPointerException when name is null")
    void testNullName() {
        assertThrows(
                NullPointerException.class,
                () -> new SchemaOnlyTool(null, "description", Map.of()));
    }

    @Test
    @DisplayName("Should throw NullPointerException when description is null")
    void testNullDescription() {
        assertThrows(NullPointerException.class, () -> new SchemaOnlyTool("name", null, Map.of()));
    }

    @Test
    @DisplayName("Should handle null parameters by using empty map")
    void testNullParameters() {
        SchemaOnlyTool tool = new SchemaOnlyTool("name", "description", null);
        assertNotNull(tool.getParameters());
        assertTrue(tool.getParameters().isEmpty());
    }

    @Test
    @DisplayName("Should throw UnsupportedOperationException on callAsync")
    void testCallAsyncThrowsException() {
        ToolUseBlock toolUse =
                ToolUseBlock.builder()
                        .id("test-id")
                        .name("query_database")
                        .input(Map.of("sql", "SELECT * FROM users"))
                        .build();

        ToolCallParam param =
                ToolCallParam.builder().toolUseBlock(toolUse).input(toolUse.getInput()).build();

        StepVerifier.create(schemaOnlyTool.callAsync(param))
                .expectError(ToolSuspendException.class)
                .verify();
    }

    @Test
    @DisplayName("Should have immutable parameters")
    void testParametersImmutability() {
        Map<String, Object> parameters = schemaOnlyTool.getParameters();
        assertThrows(UnsupportedOperationException.class, () -> parameters.put("new_key", "value"));
    }

    @Test
    @DisplayName("Should support strict mode configuration via 4-arg constructor")
    void testStrictModeConfiguration() {
        Map<String, Object> params =
                Map.of("type", "object", "properties", Map.of("id", Map.of("type", "integer")));

        SchemaOnlyTool toolWithStrict = new SchemaOnlyTool("get_user", "Get user", params, true);
        assertEquals(Boolean.TRUE, toolWithStrict.getStrict());

        SchemaOnlyTool toolWithoutStrict =
                new SchemaOnlyTool("get_user", "Get user", params, false);
        assertEquals(Boolean.FALSE, toolWithoutStrict.getStrict());

        SchemaOnlyTool toolUnspecifiedStrict =
                new SchemaOnlyTool("get_user", "Get user", params, null);
        assertNull(toolUnspecifiedStrict.getStrict());
    }

    @Test
    @DisplayName("Should support deferLoading configuration via 5-arg constructor")
    void testDeferLoadingConfiguration() {
        Map<String, Object> params =
                Map.of("type", "object", "properties", Map.of("id", Map.of("type", "integer")));

        SchemaOnlyTool deferredTool =
                new SchemaOnlyTool("get_user", "Get user", params, null, true);
        assertEquals(Boolean.TRUE, deferredTool.getDeferLoading());

        SchemaOnlyTool unspecifiedTool = new SchemaOnlyTool("get_user", "Get user", params, null);
        assertNull(unspecifiedTool.getDeferLoading());
    }

    @Test
    @DisplayName("Should defensively copy parameters map to prevent external mutations")
    void testDefensiveCopyOfParameters() {
        Map<String, Object> originalParams = new java.util.HashMap<>();
        originalParams.put("type", "object");
        originalParams.put("sql", "SELECT 1");

        // Create tool with the original parameters map
        SchemaOnlyTool tool = new SchemaOnlyTool("query", "Query tool", originalParams);

        // Mutate the original parameters map
        originalParams.put("sql", "MODIFIED");
        originalParams.put("newKey", "newValue");

        // Verify that the tool's parameters were not affected by external mutations
        Map<String, Object> toolParams = tool.getParameters();
        assertEquals("SELECT 1", toolParams.get("sql"), "Original value should be preserved");
        assertNull(toolParams.get("newKey"), "External mutation should not be visible");

        // Verify exactly the expected entries are in the tool's parameters
        assertEquals(2, toolParams.size(), "Tool should have only the original 2 entries");
    }

    @Test
    @DisplayName("Should preserve parameter order when copying a ToolSchema")
    void testParameterOrderPreservedFromToolSchema() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("zeta", Map.of("type", "string"));
        properties.put("alpha", Map.of("type", "integer"));

        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("type", "object");
        parameters.put("properties", properties);
        parameters.put("required", List.of("zeta"));

        ToolSchema schema =
                ToolSchema.builder()
                        .name("ordered_query")
                        .description("Ordered query")
                        .parameters(parameters)
                        .build();

        SchemaOnlyTool tool = new SchemaOnlyTool(schema);

        assertEquals(
                List.of("type", "properties", "required"),
                new ArrayList<>(tool.getParameters().keySet()));
        assertEquals(
                List.of("zeta", "alpha"),
                new ArrayList<>(((Map<?, ?>) tool.getParameters().get("properties")).keySet()));
    }

    @Test
    @DisplayName("Should preserve strict mode when delegating through 3-arg constructor")
    void testStrictModePreservedInThreeArgConstructor() {
        Map<String, Object> params = Map.of("type", "object");

        SchemaOnlyTool tool = new SchemaOnlyTool("test_tool", "Test tool", params);

        // Verify that 3-arg constructor sets strict to null (unspecified)
        assertNull(tool.getStrict());
    }
}
