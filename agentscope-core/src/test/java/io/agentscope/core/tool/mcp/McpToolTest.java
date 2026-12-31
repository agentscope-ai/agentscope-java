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
package io.agentscope.core.tool.mcp;

import static org.junit.Assert.assertThrows;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.ToolCallParam;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class McpToolTest {

    private McpClientWrapper mockClientWrapper;
    private Map<String, Object> parameters;

    @BeforeEach
    void setUp() {
        // McpTool.callAsync reads the connection-level switch live; default it to on.
        mockClientWrapper = McpClientWrapperTestSupport.mockWrapper("test-client", true);

        parameters = new HashMap<>();
        parameters.put("type", "object");
        parameters.put("properties", new HashMap<>());
    }

    @Test
    void testMergeArguments_NullInputWithoutPresetReturnsEmptyMap() {
        McpTool tool = new McpTool("test-tool", "A test tool", parameters, mockClientWrapper);

        Map<String, Object> result = tool.mergeArguments(null);

        assertNotNull(result);
        assertTrue(result.isEmpty());
    }

    @Test
    void testMergeArguments_NullInputWithPresetReturnsPresetCopy() {
        Map<String, Object> preset = new HashMap<>();
        preset.put("presetKey", "presetValue");
        McpTool tool =
                new McpTool(
                        "test-tool",
                        "A test tool",
                        parameters,
                        null,
                        mockClientWrapper,
                        preset,
                        "test-client",
                        false);

        Map<String, Object> result = tool.mergeArguments(null);

        assertEquals(1, result.size());
        assertEquals("presetValue", result.get("presetKey"));
        // The result must be a defensive copy: mutating it must not affect the preset
        result.put("mutated", "value");
        assertFalse(preset.containsKey("mutated"));
    }

    @Test
    void testConstructor_WithoutPresetArgs() {
        McpTool tool = new McpTool("test-tool", "A test tool", parameters, mockClientWrapper);

        assertEquals("test-tool", tool.getName());
        assertEquals("A test tool", tool.getDescription());
        assertEquals(parameters, tool.getParameters());
        assertNull(tool.getOutputSchema());
        assertEquals("test-client", tool.getClientName());
        assertNull(tool.getPresetArguments());
    }

    @Test
    void testConstructor_WithOutputSchema() {
        Map<String, Object> outputSchema = new HashMap<>();
        outputSchema.put("type", "object");
        outputSchema.put("properties", Map.of("answer", Map.of("type", "string")));

        McpTool tool =
                new McpTool(
                        "test-tool",
                        "A test tool",
                        parameters,
                        outputSchema,
                        mockClientWrapper,
                        null);

        assertNotNull(tool.getOutputSchema());
        assertEquals("object", tool.getOutputSchema().get("type"));
        assertTrue(tool.getOutputSchema().containsKey("properties"));
    }

    @Test
    void testConstructor_PreservesOutputSchemaOrder() {
        Map<String, Object> outputProperties = new LinkedHashMap<>();
        outputProperties.put("zeta", Map.of("type", "string"));
        outputProperties.put("alpha", Map.of("type", "integer"));

        Map<String, Object> outputSchema = new LinkedHashMap<>();
        outputSchema.put("properties", outputProperties);
        outputSchema.put("type", "object");

        McpTool tool =
                new McpTool(
                        "test-tool",
                        "A test tool",
                        parameters,
                        outputSchema,
                        mockClientWrapper,
                        null);

        assertEquals(
                List.of("properties", "type"), new ArrayList<>(tool.getOutputSchema().keySet()));
        assertEquals(
                List.of("zeta", "alpha"),
                new ArrayList<>(((Map<?, ?>) tool.getOutputSchema().get("properties")).keySet()));
    }

    @Test
    void testConstructor_WithPresetArgs() {
        Map<String, Object> presetArgs = new HashMap<>();
        presetArgs.put("preset1", "value1");
        presetArgs.put("preset2", 42);

        McpTool tool =
                new McpTool("test-tool", "A test tool", parameters, mockClientWrapper, presetArgs);

        assertEquals("test-tool", tool.getName());
        assertNotNull(tool.getPresetArguments());
        assertEquals(2, tool.getPresetArguments().size());
        assertEquals("value1", tool.getPresetArguments().get("preset1"));
        assertEquals(42, tool.getPresetArguments().get("preset2"));
    }

    @Test
    void testConstructor_WithNullPresetArgs() {
        McpTool tool = new McpTool("test-tool", "A test tool", parameters, mockClientWrapper, null);

        assertNull(tool.getPresetArguments());
    }

    @Test
    void testGetName() {
        McpTool tool = new McpTool("my-tool", "Description", parameters, mockClientWrapper);
        assertEquals("my-tool", tool.getName());
    }

    @Test
    void testGetDescription() {
        McpTool tool =
                new McpTool("tool", "This is a test description", parameters, mockClientWrapper);
        assertEquals("This is a test description", tool.getDescription());
    }

    @Test
    void testGetParameters() {
        Map<String, Object> customParams = new HashMap<>();
        customParams.put("type", "object");
        customParams.put("required", List.of("param1"));

        McpTool tool = new McpTool("tool", "Description", customParams, mockClientWrapper);

        Map<String, Object> result = tool.getParameters();
        assertEquals("object", result.get("type"));
        assertTrue(result.containsKey("required"));
    }

    @Test
    void testGetClientName() {
        McpTool tool = new McpTool("tool", "Description", parameters, mockClientWrapper);
        assertEquals("test-client", tool.getClientName());
    }

    @Test
    void testCallAsync_Success() {
        McpTool tool = new McpTool("test-tool", "Description", parameters, mockClientWrapper);

        Map<String, Object> input = new HashMap<>();
        input.put("param1", "value1");

        McpSchema.TextContent resultContent =
                McpSchema.TextContent.builder("Success result").build();
        McpSchema.CallToolResult mcpResult =
                McpSchema.CallToolResult.builder()
                        .content(List.of(resultContent))
                        .isError(false)
                        .build();

        when(mockClientWrapper.callTool(eq("test-tool"), any(), any()))
                .thenReturn(Mono.just(mcpResult));

        ToolResultBlock result =
                tool.callAsync(ToolCallParam.builder().input(input).build()).block();
        assertNotNull(result);
        assertFalse(result.getOutput().isEmpty());
        String outputText = ((TextBlock) result.getOutput().get(0)).getText();
        assertFalse(outputText.startsWith("Error:"));

        verify(mockClientWrapper).callTool(eq("test-tool"), any(), any());
    }

    @Test
    void testCallAsync_WithEmptyInput() {
        McpTool tool = new McpTool("test-tool", "Description", parameters, mockClientWrapper);

        McpSchema.TextContent resultContent = McpSchema.TextContent.builder("Success").build();
        McpSchema.CallToolResult mcpResult =
                McpSchema.CallToolResult.builder()
                        .content(List.of(resultContent))
                        .isError(false)
                        .build();

        when(mockClientWrapper.callTool(eq("test-tool"), any(), any()))
                .thenReturn(Mono.just(mcpResult));

        ToolResultBlock result =
                tool.callAsync(ToolCallParam.builder().input(new HashMap<>()).build()).block();
        assertNotNull(result);
        assertFalse(result.getOutput().isEmpty());
        String outputText = ((TextBlock) result.getOutput().get(0)).getText();
        assertFalse(outputText.startsWith("Error:"));
    }

    @Test
    void testCallAsync_WithNullInput() {
        McpTool tool = new McpTool("test-tool", "Description", parameters, mockClientWrapper);

        McpSchema.TextContent resultContent = McpSchema.TextContent.builder("Success").build();
        McpSchema.CallToolResult mcpResult =
                McpSchema.CallToolResult.builder()
                        .content(List.of(resultContent))
                        .isError(false)
                        .build();

        when(mockClientWrapper.callTool(eq("test-tool"), any(), any()))
                .thenReturn(Mono.just(mcpResult));

        ToolResultBlock result = tool.callAsync(ToolCallParam.builder().build()).block();
        assertNotNull(result);
        assertFalse(result.getOutput().isEmpty());
        String outputText = ((TextBlock) result.getOutput().get(0)).getText();
        assertFalse(outputText.startsWith("Error:"));
    }

    @Test
    void testCallAsync_MergesPresetArguments() {
        Map<String, Object> presetArgs = new HashMap<>();
        presetArgs.put("preset_key", "preset_value");
        presetArgs.put("override_me", "old_value");

        McpTool tool =
                new McpTool("test-tool", "Description", parameters, mockClientWrapper, presetArgs);

        Map<String, Object> input = new HashMap<>();
        input.put("input_key", "input_value");
        input.put("override_me", "new_value"); // Should override preset

        McpSchema.TextContent resultContent = McpSchema.TextContent.builder("Success").build();
        McpSchema.CallToolResult mcpResult =
                McpSchema.CallToolResult.builder()
                        .content(List.of(resultContent))
                        .isError(false)
                        .build();

        when(mockClientWrapper.callTool(eq("test-tool"), any(), any()))
                .thenReturn(Mono.just(mcpResult));

        ToolResultBlock result =
                tool.callAsync(ToolCallParam.builder().input(input).build()).block();
        assertNotNull(result);
        assertFalse(result.getOutput().isEmpty());
        String outputText = ((TextBlock) result.getOutput().get(0)).getText();
        assertFalse(outputText.startsWith("Error:"));

        // Verify the merged arguments were passed
        verify(mockClientWrapper).callTool(eq("test-tool"), any(Map.class), any(Map.class));
    }

    @Test
    void testCallAsync_PresetArgsOnly() {
        Map<String, Object> presetArgs = new HashMap<>();
        presetArgs.put("preset1", "value1");
        presetArgs.put("preset2", "value2");

        McpTool tool =
                new McpTool("test-tool", "Description", parameters, mockClientWrapper, presetArgs);

        McpSchema.TextContent resultContent = McpSchema.TextContent.builder("Success").build();
        McpSchema.CallToolResult mcpResult =
                McpSchema.CallToolResult.builder()
                        .content(List.of(resultContent))
                        .isError(false)
                        .build();

        when(mockClientWrapper.callTool(eq("test-tool"), any(), any()))
                .thenReturn(Mono.just(mcpResult));

        // Call with null input - should use preset args only
        ToolResultBlock result = tool.callAsync(ToolCallParam.builder().build()).block();
        assertNotNull(result);
        assertFalse(result.getOutput().isEmpty());
        String outputText = ((TextBlock) result.getOutput().get(0)).getText();
        assertFalse(outputText.startsWith("Error:"));
    }

    @Test
    void testCallAsync_ErrorHandling() {
        McpTool tool = new McpTool("test-tool", "Description", parameters, mockClientWrapper);

        when(mockClientWrapper.callTool(eq("test-tool"), any(), any()))
                .thenReturn(Mono.error(new RuntimeException("Network error")));

        ToolResultBlock result =
                tool.callAsync(ToolCallParam.builder().input(new HashMap<>()).build()).block();
        assertNotNull(result);
        assertFalse(result.getOutput().isEmpty());
        String outputText = ((TextBlock) result.getOutput().get(0)).getText();
        assertTrue(outputText.startsWith("Error:"));
        assertTrue(outputText.contains("MCP tool error"));
        assertTrue(outputText.contains("Network error"));
    }

    @Test
    void testCallAsync_ErrorWithNullMessage() {
        McpTool tool = new McpTool("test-tool", "Description", parameters, mockClientWrapper);

        when(mockClientWrapper.callTool(eq("test-tool"), any(), any()))
                .thenReturn(Mono.error(new NullPointerException()));

        ToolResultBlock result =
                tool.callAsync(ToolCallParam.builder().input(new HashMap<>()).build()).block();
        assertNotNull(result);
        assertFalse(result.getOutput().isEmpty());
        String outputText = ((TextBlock) result.getOutput().get(0)).getText();
        assertTrue(outputText.startsWith("Error:"));
        assertTrue(outputText.contains("MCP tool error"));
        assertTrue(outputText.contains("NullPointerException"));
    }

    @Test
    void testGetPresetArguments_ReturnsDefensiveCopy() {
        Map<String, Object> presetArgs = new HashMap<>();
        presetArgs.put("key", "value");

        McpTool tool =
                new McpTool("test-tool", "Description", parameters, mockClientWrapper, presetArgs);

        Map<String, Object> retrieved1 = tool.getPresetArguments();
        Map<String, Object> retrieved2 = tool.getPresetArguments();

        // Should return different instances (defensive copy)
        assertTrue(retrieved1 != retrieved2);
        assertEquals(retrieved1, retrieved2);

        // Modifying returned map should not affect the tool's internal state
        retrieved1.put("new_key", "new_value");
        Map<String, Object> retrieved3 = tool.getPresetArguments();
        assertFalse(retrieved3.containsKey("new_key"));
    }

    @Test
    void testConvertMcpSchemaToParameters_NullSchema() {
        Map<String, Object> result = McpTool.convertMcpSchemaToParameters(null, null);

        assertNotNull(result);
        assertEquals("object", result.get("type"));
        assertTrue(result.containsKey("properties"));
        assertTrue(result.containsKey("required"));
        assertTrue(((Map<?, ?>) result.get("properties")).isEmpty());
        assertTrue(((List<?>) result.get("required")).isEmpty());
    }

    @Test
    void testConvertMcpSchemaToParameters_CompleteSchema() {
        Map<String, Object> properties = new HashMap<>();
        properties.put("param1", Map.of("type", "string"));
        properties.put("param2", Map.of("type", "number"));

        List<String> required = List.of("param1");

        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);
        schema.put("additionalProperties", true);

        Map<String, Object> result = McpTool.convertMcpSchemaToParameters(schema, null);

        assertNotNull(result);
        assertEquals("object", result.get("type"));
        assertEquals(properties, result.get("properties"));
        assertEquals(required, result.get("required"));
        assertEquals(true, result.get("additionalProperties"));
    }

    @Test
    void testConvertMcpSchemaToParameters_PreservesSchemaKeyOrder() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("zeta", Map.of("type", "string"));
        properties.put("alpha", Map.of("type", "integer"));

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("$schema", "https://json-schema.org/draft/2020-12/schema");
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("zeta"));

        Map<String, Object> result = McpTool.convertMcpSchemaToParameters(schema, null);

        assertEquals(
                List.of("$schema", "type", "properties", "required"),
                new ArrayList<>(result.keySet()));
        assertEquals(
                List.of("zeta", "alpha"),
                new ArrayList<>(((Map<?, ?>) result.get("properties")).keySet()));
    }

    @Test
    void testConvertMcpSchemaToParameters_PreservesAdvancedJsonSchemaKeywords() {
        Map<String, Object> properties = new HashMap<>();
        properties.put("visible", Map.of("type", "string"));
        properties.put("hidden", Map.of("type", "string"));

        List<String> required = List.of("visible", "hidden");
        List<Map<String, Object>> allOf = List.of(Map.of("$ref", "#/$defs/base"));
        Map<String, Object> patternProperties = Map.of("^metadata_", Map.of("type", "string"));
        List<Map<String, Object>> prefixItems =
                List.of(Map.of("type", "string"), Map.of("type", "number"));

        Map<String, Object> schema = new HashMap<>();
        schema.put("$schema", "https://json-schema.org/draft/2020-12/schema");
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);
        schema.put("allOf", allOf);
        schema.put("patternProperties", patternProperties);
        schema.put("prefixItems", prefixItems);
        schema.put("propertyNames", Map.of("pattern", "^[a-z][a-zA-Z0-9]*$"));
        schema.put("$defs", Map.of("base", Map.of("type", "object")));

        Map<String, Object> result = McpTool.convertMcpSchemaToParameters(schema, Set.of("hidden"));

        assertEquals("https://json-schema.org/draft/2020-12/schema", result.get("$schema"));
        assertEquals(allOf, result.get("allOf"));
        assertEquals(patternProperties, result.get("patternProperties"));
        assertEquals(prefixItems, result.get("prefixItems"));
        assertEquals(Map.of("pattern", "^[a-z][a-zA-Z0-9]*$"), result.get("propertyNames"));
        assertEquals(Map.of("base", Map.of("type", "object")), result.get("$defs"));

        Map<?, ?> resultProperties = (Map<?, ?>) result.get("properties");
        assertTrue(resultProperties.containsKey("visible"));
        assertFalse(resultProperties.containsKey("hidden"));

        List<?> resultRequired = (List<?>) result.get("required");
        assertTrue(resultRequired.contains("visible"));
        assertFalse(resultRequired.contains("hidden"));
    }

    @Test
    void testConvertMcpSchemaToParameters_NullType() {
        Map<String, Object> schema = new HashMap<>();

        Map<String, Object> result = McpTool.convertMcpSchemaToParameters(schema, null);

        assertNotNull(result);
        assertEquals("object", result.get("type")); // Defaults to "object"
        assertNotNull(result.get("properties"));
        assertNotNull(result.get("required"));
    }

    @Test
    void testConvertMcpSchemaToParameters_EmptyProperties() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("properties", new HashMap<>());
        schema.put("required", new ArrayList<>());

        Map<String, Object> result = McpTool.convertMcpSchemaToParameters(schema, null);

        assertNotNull(result);
        assertTrue(((Map<?, ?>) result.get("properties")).isEmpty());
        assertTrue(((List<?>) result.get("required")).isEmpty());
        assertFalse(result.containsKey("additionalProperties")); // Should be omitted if null
    }

    @Test
    void testConvertMcpSchemaToParameters_WithAdditionalProperties() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("additionalProperties", false);

        Map<String, Object> result = McpTool.convertMcpSchemaToParameters(schema, null);

        assertNotNull(result);
        assertTrue(result.containsKey("additionalProperties"));
        assertEquals(false, result.get("additionalProperties"));
    }

    @Test
    void testConvertMcpSchemaToParameters_ComplexProperties() {
        Map<String, Object> properties = new HashMap<>();
        properties.put(
                "user",
                Map.of("type", "object", "properties", Map.of("name", Map.of("type", "string"))));

        List<String> required = List.of("user");

        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);

        Map<String, Object> result = McpTool.convertMcpSchemaToParameters(schema, null);

        assertNotNull(result);
        Map<?, ?> resultProperties = (Map<?, ?>) result.get("properties");
        assertTrue(resultProperties.containsKey("user"));
        Map<?, ?> userProperty = (Map<?, ?>) resultProperties.get("user");
        assertEquals("object", userProperty.get("type"));
    }

    @Test
    void testMergeArguments_BothEmpty() {
        McpTool tool =
                new McpTool(
                        "test-tool", "Description", parameters, mockClientWrapper, new HashMap<>());

        McpSchema.TextContent resultContent = McpSchema.TextContent.builder("Success").build();
        McpSchema.CallToolResult mcpResult =
                McpSchema.CallToolResult.builder()
                        .content(List.of(resultContent))
                        .isError(false)
                        .build();

        when(mockClientWrapper.callTool(eq("test-tool"), any(), any()))
                .thenReturn(Mono.just(mcpResult));

        ToolResultBlock result =
                tool.callAsync(ToolCallParam.builder().input(new HashMap<>()).build()).block();
        assertNotNull(result);
        assertFalse(result.getOutput().isEmpty());
        String outputText = ((TextBlock) result.getOutput().get(0)).getText();
        assertFalse(outputText.startsWith("Error:"));
    }

    @Test
    void testMergeArguments_InputOverridesPreset() {
        Map<String, Object> presetArgs = new HashMap<>();
        presetArgs.put("key", "preset_value");

        McpTool tool =
                new McpTool("test-tool", "Description", parameters, mockClientWrapper, presetArgs);

        Map<String, Object> input = new HashMap<>();
        input.put("key", "input_value");

        McpSchema.TextContent resultContent = McpSchema.TextContent.builder("Success").build();
        McpSchema.CallToolResult mcpResult =
                McpSchema.CallToolResult.builder()
                        .content(List.of(resultContent))
                        .isError(false)
                        .build();

        when(mockClientWrapper.callTool(eq("test-tool"), any(), any()))
                .thenReturn(Mono.just(mcpResult));

        // The merged args should have input_value (not preset_value)
        ToolResultBlock result =
                tool.callAsync(ToolCallParam.builder().input(input).build()).block();
        assertNotNull(result);
        assertFalse(result.getOutput().isEmpty());
        String outputText = ((TextBlock) result.getOutput().get(0)).getText();
        assertFalse(outputText.startsWith("Error:"));
    }

    @Test
    void testConvertMcpSchemaToParameters_WithExcludeParams() {
        // Create a schema with properties and required fields
        Map<String, Object> properties = new HashMap<>();
        properties.put("param1", Map.of("type", "string", "description", "First parameter"));
        properties.put("param2", Map.of("type", "number", "description", "Second parameter"));
        properties.put("param3", Map.of("type", "boolean", "description", "Third parameter"));

        List<String> required = List.of("param1", "param2", "param3");

        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);

        // Exclude some parameters
        Set<String> excludeParams = Set.of("param2", "param3");

        Map<String, Object> result = McpTool.convertMcpSchemaToParameters(schema, excludeParams);

        assertNotNull(result);
        assertEquals("object", result.get("type"));

        // Check that excluded properties are removed
        Map<String, Object> resultProperties = (Map<String, Object>) result.get("properties");
        assertTrue(resultProperties.containsKey("param1"));
        assertFalse(resultProperties.containsKey("param2"));
        assertFalse(resultProperties.containsKey("param3"));

        // Check that excluded required fields are removed
        List<String> resultRequired = (List<String>) result.get("required");
        assertTrue(resultRequired.contains("param1"));
        assertFalse(resultRequired.contains("param2"));
        assertFalse(resultRequired.contains("param3"));
    }

    @Test
    void testConvertMcpSchemaToParameters_WithExcludeParams_EmptyExcludes() {
        // Create a schema with properties and required fields
        Map<String, Object> properties = new HashMap<>();
        properties.put("param1", Map.of("type", "string"));
        properties.put("param2", Map.of("type", "number"));

        List<String> required = List.of("param1", "param2");

        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);

        // Pass empty exclude set
        Set<String> excludeParams = Set.of();

        Map<String, Object> result = McpTool.convertMcpSchemaToParameters(schema, excludeParams);

        assertNotNull(result);
        assertEquals("object", result.get("type"));

        // All properties and required fields should remain
        Map<String, Object> resultProperties = (Map<String, Object>) result.get("properties");
        assertTrue(resultProperties.containsKey("param1"));
        assertTrue(resultProperties.containsKey("param2"));

        List<String> resultRequired = (List<String>) result.get("required");
        assertTrue(resultRequired.contains("param1"));
        assertTrue(resultRequired.contains("param2"));
    }

    @Test
    void testConvertMcpSchemaToParameters_WithExcludeParams_NullExcludes() {
        // Create a schema with properties and required fields
        Map<String, Object> properties = new HashMap<>();
        properties.put("param1", Map.of("type", "string"));
        properties.put("param2", Map.of("type", "number"));

        List<String> required = List.of("param1", "param2");

        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);

        // Pass null exclude set
        Map<String, Object> result = McpTool.convertMcpSchemaToParameters(schema, null);

        assertNotNull(result);
        assertEquals("object", result.get("type"));

        // All properties and required fields should remain
        Map<String, Object> resultProperties = (Map<String, Object>) result.get("properties");
        assertTrue(resultProperties.containsKey("param1"));
        assertTrue(resultProperties.containsKey("param2"));

        List<String> resultRequired = (List<String>) result.get("required");
        assertTrue(resultRequired.contains("param1"));
        assertTrue(resultRequired.contains("param2"));
    }

    @Test
    void testConvertMcpSchemaToParameters_WithExcludeParams_NonExistentParams() {
        // Create a schema with properties and required fields
        Map<String, Object> properties = new HashMap<>();
        properties.put("param1", Map.of("type", "string"));
        properties.put("param2", Map.of("type", "number"));

        List<String> required = List.of("param1", "param2");

        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);

        // Exclude parameters that don't exist in the schema
        Set<String> excludeParams = Set.of("nonexistent1", "nonexistent2");

        Map<String, Object> result = McpTool.convertMcpSchemaToParameters(schema, excludeParams);

        assertNotNull(result);
        assertEquals("object", result.get("type"));

        // Properties and required fields should remain unchanged
        Map<String, Object> resultProperties = (Map<String, Object>) result.get("properties");
        assertTrue(resultProperties.containsKey("param1"));
        assertTrue(resultProperties.containsKey("param2"));

        List<String> resultRequired = (List<String>) result.get("required");
        assertTrue(resultRequired.contains("param1"));
        assertTrue(resultRequired.contains("param2"));
    }

    // ==================== Issue #893: $defs Support Tests ====================

    @Test
    void testConvertMcpSchemaToParameters_WithDefs() {
        // Create Material definition in $defs
        Map<String, Object> materialDef = new HashMap<>();
        materialDef.put("type", "object");
        materialDef.put(
                "properties",
                Map.of("key", Map.of("type", "string"), "value", Map.of("type", "string")));

        Map<String, Object> defs = new HashMap<>();
        defs.put("Material", materialDef);

        // Create properties with $ref reference
        Map<String, Object> materialProperty = new HashMap<>();
        materialProperty.put("type", "object");
        materialProperty.put(
                "properties",
                Map.of(
                        "searchMaterialList",
                        Map.of("type", "array", "items", Map.of("$ref", "#/$defs/Material"))));

        Map<String, Object> properties = new HashMap<>();
        properties.put("request", materialProperty);

        // Create MCP JsonSchema with defs
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("request"));
        schema.put("$defs", defs);

        Map<String, Object> result = McpTool.convertMcpSchemaToParameters(schema, null);

        assertNotNull(result);
        assertEquals("object", result.get("type"));

        // Verify $defs field is correctly copied
        assertTrue(result.containsKey("$defs"), "$defs should be present in converted schema");
        Map<?, ?> resultDefs = (Map<?, ?>) result.get("$defs");
        assertTrue(
                resultDefs.containsKey("Material"),
                "Material definition should be present in $defs");
    }

    @Test
    void testConvertMcpSchemaToParameters_WithDefinitions() {
        // Create Material definition in definitions (legacy JSON Schema)
        Map<String, Object> materialDef = new HashMap<>();
        materialDef.put("type", "object");
        materialDef.put("properties", Map.of("key", Map.of("type", "string")));

        Map<String, Object> definitions = new HashMap<>();
        definitions.put("Material", materialDef);

        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("properties", new HashMap<>());
        schema.put("required", new ArrayList<>());
        schema.put("definitions", definitions);

        Map<String, Object> result = McpTool.convertMcpSchemaToParameters(schema, null);

        assertNotNull(result);

        // Verify definitions field is correctly copied
        assertTrue(
                result.containsKey("definitions"),
                "definitions should be present in converted schema");
        Map<?, ?> resultDefinitions = (Map<?, ?>) result.get("definitions");
        assertTrue(
                resultDefinitions.containsKey("Material"),
                "Material definition should be present in definitions");
    }

    @Test
    void testConvertMcpSchemaToParameters_WithBothDefsAndDefinitions() {
        Map<String, Object> defs = new HashMap<>();
        defs.put("NewType", Map.of("type", "string"));

        Map<String, Object> definitions = new HashMap<>();
        definitions.put("OldType", Map.of("type", "integer"));

        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("properties", new HashMap<>());
        schema.put("required", new ArrayList<>());
        schema.put("$defs", defs);
        schema.put("definitions", definitions);

        Map<String, Object> result = McpTool.convertMcpSchemaToParameters(schema, null);

        assertNotNull(result);
        assertTrue(result.containsKey("$defs"), "$defs should be present");
        assertTrue(result.containsKey("definitions"), "definitions should be present");
    }

    @Test
    void testConvertMcpSchemaToParameters_WithEmptyDefsAndDefinitions() {
        // Empty maps should not be added to result
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("properties", new HashMap<>());
        schema.put("required", new ArrayList<>());

        Map<String, Object> result = McpTool.convertMcpSchemaToParameters(schema, null);

        assertNotNull(result);
        assertFalse(result.containsKey("$defs"), "Empty $defs should not be present");
        assertFalse(result.containsKey("definitions"), "Empty definitions should not be present");
    }

    @Test
    void testConvertMcpSchemaToParameters_DefsWithMultipleDefinitions() {
        // Test $defs with multiple type definitions
        Map<String, Object> defs = new HashMap<>();
        defs.put(
                "Material",
                Map.of("type", "object", "properties", Map.of("id", Map.of("type", "string"))));
        defs.put("Category", Map.of("type", "string", "enum", List.of("A", "B", "C")));

        Map<String, Object> properties = new HashMap<>();
        properties.put(
                "items", Map.of("type", "array", "items", Map.of("$ref", "#/$defs/Material")));
        properties.put("category", Map.of("$ref", "#/$defs/Category"));

        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("items"));
        schema.put("$defs", defs);

        Map<String, Object> result = McpTool.convertMcpSchemaToParameters(schema, null);

        assertNotNull(result);
        assertTrue(result.containsKey("$defs"));
        Map<?, ?> resultDefs = (Map<?, ?>) result.get("$defs");
        assertEquals(2, resultDefs.size(), "Should have 2 definitions");
        assertTrue(resultDefs.containsKey("Material"));
        assertTrue(resultDefs.containsKey("Category"));
    }

    @Test
    void testConvertMcpSchemaToParameters_DefsWithExcludeParams() {
        // Test that $defs is preserved even when excludeParams is used
        Map<String, Object> defs = new HashMap<>();
        defs.put("ItemType", Map.of("type", "string"));

        Map<String, Object> properties = new HashMap<>();
        properties.put("name", Map.of("type", "string"));
        properties.put("hidden", Map.of("type", "string"));

        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("name", "hidden"));
        schema.put("$defs", defs);

        Map<String, Object> result = McpTool.convertMcpSchemaToParameters(schema, Set.of("hidden"));

        assertNotNull(result);
        assertTrue(result.containsKey("$defs"), "$defs should be preserved with excludeParams");
        assertFalse(
                ((Map<?, ?>) result.get("properties")).containsKey("hidden"),
                "hidden property should be excluded");
    }

    @Test
    void testConvertMcpSchemaToParameters_WithNullDefsAndDefinitions() {
        // When defs and definitions are null, they should not be added to result
        Map<String, Object> properties = new HashMap<>();
        properties.put("name", Map.of("type", "string"));

        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("name"));

        Map<String, Object> result = McpTool.convertMcpSchemaToParameters(schema, null);

        assertNotNull(result);
        assertFalse(result.containsKey("$defs"), "null $defs should not be present");
        assertFalse(result.containsKey("definitions"), "null definitions should not be present");
    }

    @Test
    void testConvertMcpSchemaToParameters_OnlyDefsNull() {
        // Test when only definitions is present, defs is null
        Map<String, Object> definitions = new HashMap<>();
        definitions.put("OldType", Map.of("type", "integer"));

        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("properties", new HashMap<>());
        schema.put("required", new ArrayList<>());
        schema.put("definitions", definitions);

        Map<String, Object> result = McpTool.convertMcpSchemaToParameters(schema, null);

        assertNotNull(result);
        assertFalse(result.containsKey("$defs"), "null $defs should not be present");
        assertTrue(result.containsKey("definitions"), "definitions should be present");
    }

    @Test
    void testConvertMcpSchemaToParameters_OnlyDefinitionsNull() {
        // Test when only defs is present, definitions is null
        Map<String, Object> defs = new HashMap<>();
        defs.put("NewType", Map.of("type", "string"));

        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("properties", new HashMap<>());
        schema.put("required", new ArrayList<>());
        schema.put("$defs", defs);

        Map<String, Object> result = McpTool.convertMcpSchemaToParameters(schema, null);

        assertNotNull(result);
        assertTrue(result.containsKey("$defs"), "$defs should be present");
        assertFalse(result.containsKey("definitions"), "null definitions should not be present");
    }

    @Test
    void testConstructor_FullConstructor_WithAllParams() {
        Map<String, Object> outputSchema = Map.of("type", "object");
        Map<String, Object> presetArgs = Map.of("key", "value");

        McpTool tool =
                new McpTool(
                        "test-tool",
                        "Description",
                        parameters,
                        outputSchema,
                        mockClientWrapper,
                        presetArgs,
                        "custom-mcp-server",
                        true);

        assertEquals("test-tool", tool.getName());
        assertEquals("Description", tool.getDescription());
        assertEquals("custom-mcp-server", tool.getMcpName());
        assertTrue(tool.isReadOnly());
        assertNotNull(tool.getOutputSchema());
        assertNotNull(tool.getPresetArguments());
        assertEquals(1, tool.getPresetArguments().size());
    }

    @Test
    void testConstructor_FullConstructor_WithNullDescription() {
        McpTool tool =
                new McpTool(
                        "test-tool",
                        null,
                        parameters,
                        null,
                        mockClientWrapper,
                        null,
                        "mcp-server",
                        false);

        assertEquals("", tool.getDescription());
    }

    @Test
    void testConstructor_FullConstructor_DefensiveCopyOutputSchema() {
        Map<String, Object> outputSchema = new HashMap<>();
        outputSchema.put("key", "value");

        McpTool tool =
                new McpTool(
                        "test-tool",
                        "Description",
                        parameters,
                        outputSchema,
                        mockClientWrapper,
                        null,
                        "mcp-server",
                        false);

        // Modify original should not affect tool
        outputSchema.put("newKey", "newValue");
        assertFalse(tool.getOutputSchema().containsKey("newKey"));
    }

    @Test
    void testConstructor_FullConstructor_DefensiveCopyPresetArgs() {
        Map<String, Object> presetArgs = new HashMap<>();
        presetArgs.put("key", "value");

        McpTool tool =
                new McpTool(
                        "test-tool",
                        "Description",
                        parameters,
                        null,
                        mockClientWrapper,
                        presetArgs,
                        "mcp-server",
                        false);

        // Modify original should not affect tool
        presetArgs.put("newKey", "newValue");
        assertFalse(tool.getPresetArguments().containsKey("newKey"));
    }

    @Test
    void testGetOutputSchema_ReturnsDefensiveCopy() {
        Map<String, Object> outputSchema = new HashMap<>();
        outputSchema.put("type", "object");
        outputSchema.put("properties", Map.of("result", Map.of("type", "string")));

        McpTool tool =
                new McpTool(
                        "test-tool",
                        "Description",
                        parameters,
                        outputSchema,
                        mockClientWrapper,
                        null,
                        "mcp-server",
                        false);

        Map<String, Object> schema1 = tool.getOutputSchema();
        Map<String, Object> schema2 = tool.getOutputSchema();

        // Should return different instances
        assertNotSame(schema1, schema2);
        assertEquals(schema1, schema2);

        // Modifying returned map should not affect internal state
        schema1.put("modified", true);
        Map<String, Object> schema3 = tool.getOutputSchema();
        assertFalse(schema3.containsKey("modified"));
    }

    @Test
    void testGetOutputSchema_Null() {
        McpTool tool = new McpTool("test-tool", "Description", parameters, mockClientWrapper);
        assertNull(tool.getOutputSchema());
    }

    // ==================== extractMcpMeta Tests ====================

    @Test
    void testCallAsync_WithMcpMetaInRuntimeContext() {
        McpTool tool = new McpTool("test-tool", "Description", parameters, mockClientWrapper);

        McpSchema.TextContent resultContent = McpSchema.TextContent.builder("Success").build();
        McpSchema.CallToolResult mcpResult =
                McpSchema.CallToolResult.builder()
                        .content(List.of(resultContent))
                        .isError(false)
                        .build();

        when(mockClientWrapper.callTool(eq("test-tool"), any(), any()))
                .thenReturn(Mono.just(mcpResult));

        // Create RuntimeContext with McpMeta
        io.agentscope.core.agent.RuntimeContext rtCtx =
                io.agentscope.core.agent.RuntimeContext.builder()
                        .put(McpMeta.class, new McpMeta(Map.of("traceId", "abc-123")))
                        .build();

        ToolResultBlock result =
                tool.callAsync(
                                ToolCallParam.builder()
                                        .input(new HashMap<>())
                                        .runtimeContext(rtCtx)
                                        .build())
                        .block();

        assertNotNull(result);
        verify(mockClientWrapper)
                .callTool(eq("test-tool"), any(), eq(Map.of("traceId", "abc-123")));
    }

    @Test
    void testCallAsync_WithEmptyMcpMeta() {
        McpTool tool = new McpTool("test-tool", "Description", parameters, mockClientWrapper);

        McpSchema.TextContent resultContent = McpSchema.TextContent.builder("Success").build();
        McpSchema.CallToolResult mcpResult =
                McpSchema.CallToolResult.builder()
                        .content(List.of(resultContent))
                        .isError(false)
                        .build();

        when(mockClientWrapper.callTool(eq("test-tool"), any(), any()))
                .thenReturn(Mono.just(mcpResult));

        // Create RuntimeContext with empty McpMeta
        io.agentscope.core.agent.RuntimeContext rtCtx =
                io.agentscope.core.agent.RuntimeContext.builder()
                        .put(McpMeta.class, new McpMeta(null))
                        .build();

        ToolResultBlock result =
                tool.callAsync(
                                ToolCallParam.builder()
                                        .input(new HashMap<>())
                                        .runtimeContext(rtCtx)
                                        .build())
                        .block();

        assertNotNull(result);
        // Should pass empty map for meta
        verify(mockClientWrapper).callTool(eq("test-tool"), any(), eq(Collections.emptyMap()));
    }

    @Test
    void testCallAsync_WithNullRuntimeContext() {
        McpTool tool = new McpTool("test-tool", "Description", parameters, mockClientWrapper);

        McpSchema.TextContent resultContent = McpSchema.TextContent.builder("Success").build();
        McpSchema.CallToolResult mcpResult =
                McpSchema.CallToolResult.builder()
                        .content(List.of(resultContent))
                        .isError(false)
                        .build();

        when(mockClientWrapper.callTool(eq("test-tool"), any(), any()))
                .thenReturn(Mono.just(mcpResult));

        ToolResultBlock result =
                tool.callAsync(
                                ToolCallParam.builder()
                                        .input(new HashMap<>())
                                        .runtimeContext(null)
                                        .build())
                        .block();

        assertNotNull(result);
        verify(mockClientWrapper).callTool(eq("test-tool"), any(), eq(Collections.emptyMap()));
    }

    @Test
    void testCallAsync_WithNullToolCallParam() {
        McpTool tool = new McpTool("test-tool", "Description", parameters, mockClientWrapper);
        ToolResultBlock result = assertDoesNotThrow(() -> tool.callAsync(null).block());
        assertTrue(
                ((TextBlock) result.getOutput().get(0))
                        .getText()
                        .contains("param must not be null"));

        Mono<ToolResultBlock> execution =
                assertDoesNotThrow(() -> tool.callAsyncForExecution(null));
        assertThrows(NullPointerException.class, () -> execution.block());
    }

    @Test
    void testExecutionChannelDefersEachInvocationAndKeepsSynchronousFailuresReactive() {
        McpTool tool = new McpTool("test-tool", "Description", parameters, mockClientWrapper);
        when(mockClientWrapper.callTool(eq("test-tool"), any(), any()))
                .thenThrow(new IllegalStateException("Connection closed"));
        ToolCallParam param = ToolCallParam.builder().input(Map.of()).build();

        Mono<ToolResultBlock> execution =
                assertDoesNotThrow(() -> tool.callAsyncForExecution(param));
        assertThrows(IllegalStateException.class, () -> execution.block());
        assertThrows(IllegalStateException.class, () -> execution.block());
        verify(mockClientWrapper, org.mockito.Mockito.times(2))
                .callTool(eq("test-tool"), any(), any());

        ToolResultBlock direct = assertDoesNotThrow(() -> tool.callAsync(param).block());
        assertTrue(((TextBlock) direct.getOutput().get(0)).getText().contains("Connection closed"));
    }

    @Test
    void testCallAsync_ErrorWithIllegalArgumentException() {
        McpTool tool = new McpTool("test-tool", "Description", parameters, mockClientWrapper);

        when(mockClientWrapper.callTool(eq("test-tool"), any(), any()))
                .thenReturn(Mono.error(new IllegalArgumentException("Invalid argument")));

        ToolResultBlock result =
                tool.callAsync(ToolCallParam.builder().input(new HashMap<>()).build()).block();
        assertNotNull(result);
        String outputText = ((TextBlock) result.getOutput().get(0)).getText();
        assertTrue(outputText.contains("Invalid argument"));
    }

    @Test
    void testMergeArguments_PresetOnly_NoInput() {
        Map<String, Object> presetArgs = new HashMap<>();
        presetArgs.put("preset1", "value1");
        presetArgs.put("preset2", "value2");

        McpTool tool =
                new McpTool("test-tool", "Description", parameters, mockClientWrapper, presetArgs);

        McpSchema.TextContent resultContent = McpSchema.TextContent.builder("Success").build();
        McpSchema.CallToolResult mcpResult =
                McpSchema.CallToolResult.builder()
                        .content(List.of(resultContent))
                        .isError(false)
                        .build();

        when(mockClientWrapper.callTool(eq("test-tool"), any(), any()))
                .thenReturn(Mono.just(mcpResult));

        ToolResultBlock result = tool.callAsync(ToolCallParam.builder().build()).block();
        assertNotNull(result);
        // Should use preset args only
        verify(mockClientWrapper).callTool(eq("test-tool"), eq(presetArgs), any());
    }

    @Test
    void testMergeArguments_NullInput_NoPresets() {
        McpTool tool = new McpTool("test-tool", "Description", parameters, mockClientWrapper);

        McpSchema.TextContent resultContent = McpSchema.TextContent.builder("Success").build();
        McpSchema.CallToolResult mcpResult =
                McpSchema.CallToolResult.builder()
                        .content(List.of(resultContent))
                        .isError(false)
                        .build();

        when(mockClientWrapper.callTool(eq("test-tool"), any(), any()))
                .thenReturn(Mono.just(mcpResult));

        ToolResultBlock result = tool.callAsync(ToolCallParam.builder().build()).block();
        assertNotNull(result);
        // Should pass empty map
        verify(mockClientWrapper).callTool(eq("test-tool"), eq(new HashMap<>()), any());
    }

    @Test
    void isFromSameSourceComparesWrapperAndRemoteTarget() {
        McpTool first = new McpTool("same-wrapper", "desc", parameters, mockClientWrapper);
        McpTool refresh = new McpTool("same-wrapper", "desc", parameters, mockClientWrapper);
        assertTrue(first.isFromSameSource(refresh), "one wrapper instance serves both tools");
        McpTool renamed =
                new McpTool(
                        "prefixed-name",
                        "same-wrapper",
                        "desc",
                        parameters,
                        null,
                        mockClientWrapper,
                        null,
                        "test-client",
                        false);
        assertTrue(first.isFromSameSource(renamed), "local names do not change the remote source");

        McpClientWrapper distinctWrapper =
                McpClientWrapperTestSupport.mockWrapper("same-name-other-wrapper", true);
        McpTool rival = new McpTool("same-wrapper", "desc", parameters, distinctWrapper);
        assertFalse(first.isFromSameSource(rival), "distinct wrappers never match");
        McpTool differentRemote =
                new McpTool(
                        "same-wrapper",
                        "other-remote",
                        "desc",
                        parameters,
                        null,
                        mockClientWrapper,
                        null,
                        "test-client",
                        false);
        assertFalse(
                first.isFromSameSource(differentRemote), "different remote targets never match");
        assertFalse(first.isFromSameSource(null), "null is never the same wrapper");
    }
}
