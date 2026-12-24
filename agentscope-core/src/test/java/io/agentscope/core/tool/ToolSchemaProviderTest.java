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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.model.ToolSchema;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class ToolSchemaProviderTest {

    private ToolRegistry registry;
    private ToolGroupManager groupManager;
    private ToolSchemaProvider schemaProvider;

    @BeforeEach
    void setUp() {
        registry = new ToolRegistry();
        groupManager = new ToolGroupManager();
        schemaProvider = new ToolSchemaProvider(registry, groupManager);
    }

    private AgentTool createMockTool(String name, String description) {
        return new AgentTool() {
            @Override
            public String getName() {
                return name;
            }

            @Override
            public String getDescription() {
                return description;
            }

            @Override
            public Map<String, Object> getParameters() {
                Map<String, Object> schema = new HashMap<>();
                schema.put("type", "object");
                Map<String, Object> properties = new HashMap<>();
                Map<String, Object> param = new HashMap<>();
                param.put("type", "string");
                properties.put("input", param);
                schema.put("properties", properties);
                schema.put("required", List.of("input"));
                return schema;
            }

            @Override
            public Mono<ToolResultBlock> callAsync(ToolCallParam input) {
                return Mono.just(ToolResultBlock.text("result"));
            }
        };
    }

    @Test
    void testGetToolSchemasEmpty() {
        // Act
        List<ToolSchema> schemas = schemaProvider.getToolSchemas();

        // Assert
        assertNotNull(schemas);
        assertTrue(schemas.isEmpty());
    }

    @Test
    void testGetToolSchemasForModelWithUngroupedTool() {
        // Arrange
        AgentTool tool = createMockTool("test_tool", "Test tool");
        RegisteredToolFunction registered = new RegisteredToolFunction(tool, null, null);
        registry.registerTool("test_tool", tool, registered);

        // Act
        List<ToolSchema> schemas = schemaProvider.getToolSchemas();

        // Assert
        assertEquals(1, schemas.size());
        ToolSchema schema = schemas.get(0);
        assertEquals("test_tool", schema.getName());
        assertEquals("Test tool", schema.getDescription());
        assertNotNull(schema.getParameters());
        assertEquals(null, schema.getOutputSchema());
    }

    @Test
    void testGetToolSchemasIncludesOutputSchemaWhenProvided() {
        AgentTool tool =
                new AgentTool() {
                    @Override
                    public String getName() {
                        return "schema_tool";
                    }

                    @Override
                    public String getDescription() {
                        return "Schema-aware tool";
                    }

                    @Override
                    public Map<String, Object> getParameters() {
                        return Map.of("type", "object", "properties", Map.of());
                    }

                    @Override
                    public Map<String, Object> getOutputSchema() {
                        return Map.of(
                                "type",
                                "object",
                                "properties",
                                Map.of("result", Map.of("type", "string")));
                    }

                    @Override
                    public Mono<ToolResultBlock> callAsync(ToolCallParam input) {
                        return Mono.just(ToolResultBlock.text("ok"));
                    }
                };
        RegisteredToolFunction registered = new RegisteredToolFunction(tool, null, null);
        registry.registerTool("schema_tool", tool, registered);

        List<ToolSchema> schemas = schemaProvider.getToolSchemas();

        assertEquals(1, schemas.size());
        assertNotNull(schemas.get(0).getOutputSchema());
        assertEquals("object", schemas.get(0).getOutputSchema().get("type"));
    }

    @Test
    void testGetToolSchemasWithActiveGroup() {
        // Arrange
        groupManager.createToolGroup("analytics", "Analytics tools", true);
        AgentTool tool = createMockTool("analyze", "Analyze data");
        RegisteredToolFunction registered = new RegisteredToolFunction(tool, null, null);
        registry.registerTool("analyze", tool, registered);
        groupManager.addToolToGroup("analytics", "analyze");

        // Act
        List<ToolSchema> schemas = schemaProvider.getToolSchemas();

        // Assert
        assertEquals(1, schemas.size());
        assertEquals("analyze", schemas.get(0).getName());
    }

    @Test
    void testGetToolSchemasFilterInactiveGroup() {
        // Arrange
        groupManager.createToolGroup("admin", "Admin tools", false);
        AgentTool tool = createMockTool("admin_command", "Admin command");
        RegisteredToolFunction registered = new RegisteredToolFunction(tool, null, null);
        registry.registerTool("admin_command", tool, registered);
        groupManager.addToolToGroup("admin", "admin_command");

        // Act
        List<ToolSchema> schemas = schemaProvider.getToolSchemas();

        // Assert
        assertTrue(schemas.isEmpty(), "Inactive group tools should be filtered out");
    }

    @Test
    void testGetToolSchemasMixedActiveInactive() {
        // Arrange - Active group
        groupManager.createToolGroup("search", "Search tools", true);
        AgentTool searchTool = createMockTool("search", "Search function");
        RegisteredToolFunction searchRegistered =
                new RegisteredToolFunction(searchTool, null, null);
        registry.registerTool("search", searchTool, searchRegistered);
        groupManager.addToolToGroup("search", "search");

        // Arrange - Inactive group
        groupManager.createToolGroup("admin", "Admin tools", false);
        AgentTool adminTool = createMockTool("admin", "Admin function");
        RegisteredToolFunction adminRegistered = new RegisteredToolFunction(adminTool, null, null);
        registry.registerTool("admin", adminTool, adminRegistered);
        groupManager.addToolToGroup("admin", "admin");

        // Arrange - Ungrouped tool
        AgentTool ungroupedTool = createMockTool("ungrouped", "Ungrouped function");
        RegisteredToolFunction ungroupedRegistered =
                new RegisteredToolFunction(ungroupedTool, null, null);
        registry.registerTool("ungrouped", ungroupedTool, ungroupedRegistered);

        // Act
        List<ToolSchema> schemas = schemaProvider.getToolSchemas();

        // Assert
        assertEquals(2, schemas.size(), "Should include active group and ungrouped tools");

        List<String> toolNames = schemas.stream().map(ToolSchema::getName).toList();

        assertTrue(toolNames.contains("search"));
        assertTrue(toolNames.contains("ungrouped"));
        assertFalse(toolNames.contains("admin"));
    }

    @Test
    void testGetToolSchemas() {
        // Arrange
        AgentTool tool = createMockTool("extended_tool", "Tool with extended params");

        Map<String, Object> additionalProps = new HashMap<>();
        Map<String, Object> extraParam = new HashMap<>();
        extraParam.put("type", "integer");
        additionalProps.put("extra", extraParam);

        ExtendedModel extendedModel = new SimpleExtendedModel(additionalProps, List.of("extra"));

        RegisteredToolFunction registered = new RegisteredToolFunction(tool, extendedModel, null);
        registry.registerTool("extended_tool", tool, registered);

        // Act
        List<ToolSchema> schemas = schemaProvider.getToolSchemas();

        // Assert
        assertEquals(1, schemas.size());
        ToolSchema schema = schemas.get(0);

        @SuppressWarnings("unchecked")
        Map<String, Object> properties =
                (Map<String, Object>) schema.getParameters().get("properties");

        assertTrue(properties.containsKey("input"), "Should have base parameter");
        assertTrue(properties.containsKey("extra"), "Should have extended parameter");
    }

    @Test
    void testGetToolSchemasMultipleTools() {
        // Arrange
        AgentTool tool1 = createMockTool("tool1", "First tool");
        AgentTool tool2 = createMockTool("tool2", "Second tool");
        AgentTool tool3 = createMockTool("tool3", "Third tool");

        registry.registerTool("tool1", tool1, new RegisteredToolFunction(tool1, null, null));
        registry.registerTool("tool2", tool2, new RegisteredToolFunction(tool2, null, null));
        registry.registerTool("tool3", tool3, new RegisteredToolFunction(tool3, null, null));

        // Act
        List<ToolSchema> schemas = schemaProvider.getToolSchemas();

        // Assert
        assertEquals(3, schemas.size());

        List<String> toolNames = schemas.stream().map(ToolSchema::getName).toList();

        assertTrue(toolNames.contains("tool1"));
        assertTrue(toolNames.contains("tool2"));
        assertTrue(toolNames.contains("tool3"));
    }

    @Test
    void testGetToolSchemasPreserveStrictFromAgentTool() {
        AgentTool strictTool =
                new AgentTool() {
                    @Override
                    public String getName() {
                        return "strict_tool";
                    }

                    @Override
                    public String getDescription() {
                        return "Strict tool";
                    }

                    @Override
                    public Map<String, Object> getParameters() {
                        return Map.of("type", "object");
                    }

                    @Override
                    public Boolean getStrict() {
                        return true;
                    }

                    @Override
                    public Mono<ToolResultBlock> callAsync(ToolCallParam input) {
                        return Mono.just(ToolResultBlock.text("ok"));
                    }
                };

        RegisteredToolFunction registered = new RegisteredToolFunction(strictTool, null, null);
        registry.registerTool("strict_tool", strictTool, registered);

        List<ToolSchema> schemas = schemaProvider.getToolSchemas();
        assertEquals(1, schemas.size());
        assertEquals(Boolean.TRUE, schemas.get(0).getStrict());
    }

    @Test
    void testGetToolSchemasPreserveDeferLoadingFromAgentTool() {
        AgentTool deferredTool =
                new AgentTool() {
                    @Override
                    public String getName() {
                        return "deferred_tool";
                    }

                    @Override
                    public String getDescription() {
                        return "Deferred tool";
                    }

                    @Override
                    public Map<String, Object> getParameters() {
                        return Map.of("type", "object");
                    }

                    @Override
                    public Boolean getDeferLoading() {
                        return true;
                    }

                    @Override
                    public Mono<ToolResultBlock> callAsync(ToolCallParam input) {
                        return Mono.just(ToolResultBlock.text("ok"));
                    }
                };

        RegisteredToolFunction registered = new RegisteredToolFunction(deferredTool, null, null);
        registry.registerTool("deferred_tool", deferredTool, registered);

        List<ToolSchema> schemas = schemaProvider.getToolSchemas();
        assertEquals(1, schemas.size());
        assertEquals(Boolean.TRUE, schemas.get(0).getDeferLoading());
    }

    @Test
    void testGetToolSchemasDeterministicLexicographicalOrderAcrossRegistrationOrders() {
        ToolRegistry registryA = new ToolRegistry();
        ToolGroupManager groupManagerA = new ToolGroupManager();
        ToolSchemaProvider providerA = new ToolSchemaProvider(registryA, groupManagerA);
        groupManagerA.createToolGroup("grp", "group", true);

        ToolRegistry registryB = new ToolRegistry();
        ToolGroupManager groupManagerB = new ToolGroupManager();
        ToolSchemaProvider providerB = new ToolSchemaProvider(registryB, groupManagerB);
        groupManagerB.createToolGroup("grp", "group", true);

        for (String name : List.of("zeta", "g_zebra", "alpha", "g_beta", "mid")) {
            AgentTool tool = createMockTool(name, "desc-" + name);
            registryA.registerTool(name, tool, new RegisteredToolFunction(tool, null, null));
            if (name.startsWith("g_")) {
                groupManagerA.addToolToGroup("grp", name);
            }
        }

        for (String name : List.of("mid", "g_beta", "zeta", "alpha", "g_zebra")) {
            AgentTool tool = createMockTool(name, "desc-" + name);
            registryB.registerTool(name, tool, new RegisteredToolFunction(tool, null, null));
            if (name.startsWith("g_")) {
                groupManagerB.addToolToGroup("grp", name);
            }
        }

        List<String> expectedAll = List.of("alpha", "g_beta", "g_zebra", "mid", "zeta");
        List<String> expectedUngrouped = List.of("alpha", "mid", "zeta");

        assertEquals(
                expectedAll, providerA.getToolSchemas().stream().map(ToolSchema::getName).toList());
        assertEquals(
                expectedAll, providerB.getToolSchemas().stream().map(ToolSchema::getName).toList());
        assertEquals(
                expectedAll,
                providerA.getToolSchemas(List.of("grp")).stream()
                        .map(ToolSchema::getName)
                        .toList());
        assertEquals(
                expectedAll,
                providerB.getToolSchemas(List.of("grp")).stream()
                        .map(ToolSchema::getName)
                        .toList());
        assertEquals(
                expectedUngrouped,
                providerA.getToolSchemas(List.of()).stream().map(ToolSchema::getName).toList());
        assertEquals(
                expectedUngrouped,
                providerB.getToolSchemas(List.of()).stream().map(ToolSchema::getName).toList());
    }
}
