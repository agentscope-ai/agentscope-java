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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.CapabilitySurface;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.ToolContextState;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.agentscope.core.tool.mcp.McpClientWrapperTestSupport;
import io.agentscope.core.tool.mcp.McpTool;
import io.agentscope.core.tool.test.GrantTestUtils;
import io.agentscope.core.tool.test.SampleTools;
import io.agentscope.core.tool.test.ToolTestUtils;
import io.agentscope.core.util.JsonUtils;
import io.modelcontextprotocol.spec.McpSchema;
import java.lang.reflect.Type;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/**
 * Unit tests for Toolkit.
 *
 * <p>These tests verify tool registration, discovery, execution, parameter validation, and
 * multi-tool management.
 *
 * <p>Tagged as "unit" - fast running tests without external dependencies.
 */
@Tag("unit")
@DisplayName("Toolkit Unit Tests")
class ToolkitTest {

    private Toolkit toolkit;
    private SampleTools sampleTools;

    @BeforeEach
    void setUp() {
        toolkit = new Toolkit();
        sampleTools = new SampleTools();
    }

    /**
     * Helper method to check if a ToolResultBlock represents an error.
     * Error results have output containing TextBlock with text starting with "Error:"
     */
    private boolean isErrorResult(ToolResultBlock result) {
        if (result == null || result.getOutput() == null || result.getOutput().isEmpty()) {
            return false;
        }
        return result.getOutput().stream()
                .filter(block -> block instanceof TextBlock)
                .map(block -> ((TextBlock) block).getText())
                .anyMatch(text -> text != null && text.startsWith("Error:"));
    }

    /**
     * Helper method to extract text content from ToolResultBlock.
     */
    private String getResultText(ToolResultBlock result) {
        if (result == null || result.getOutput() == null || result.getOutput().isEmpty()) {
            return "";
        }
        return result.getOutput().stream()
                .filter(block -> block instanceof TextBlock)
                .map(block -> ((TextBlock) block).getText())
                .findFirst()
                .orElse("");
    }

    @Test
    void externalRoutingPreservesTheRegistrationAndIsolatesBrainFromHands() {
        toolkit.registerTool(sampleTools);
        var brain = toolkit.copy();
        var tool = brain.getTool("add");
        brain.routeExternally("add");
        var call =
                ToolUseBlock.builder().id("call").name("add").input(Map.of("a", 2, "b", 3)).build();
        var param = ToolCallParam.builder().toolUseBlock(call).input(call.getInput()).build();

        assertSame(tool, brain.getTool("add"));
        assertTrue(brain.copy().callTool(param).block().isSuspended());
        assertEquals("5", getResultText(toolkit.callTool(param).block()));
        assertThrows(IllegalArgumentException.class, () -> brain.routeExternally("missing"));
    }

    @Test
    @DisplayName("Should register tools from object")
    void testToolRegistration() {
        // Register sample tools (pass instance, not class)
        assertDoesNotThrow(
                () -> {
                    toolkit.registerTool(sampleTools);
                });

        // Verify tools are registered
        Set<String> toolNames = toolkit.getToolNames();
        assertNotNull(toolNames, "Tool names should not be null");

        // Should have multiple tools from SampleTools class
        assertTrue(toolNames.size() > 0, "Should have at least one tool registered");
    }

    @Test
    @DisplayName("Should discover registered tools")
    void testToolDiscovery() {
        // Register tools
        toolkit.registerTool(sampleTools);

        // Get all tool names
        Set<String> toolNames = toolkit.getToolNames();
        assertNotNull(toolNames);
        assertTrue(toolNames.size() > 0);

        // Verify each tool can be retrieved
        for (String toolName : toolNames) {
            AgentTool tool = toolkit.getTool(toolName);
            assertNotNull(tool, "Should be able to get tool: " + toolName);
            assertNotNull(tool.getName(), "Tool should have a name");
            assertNotNull(tool.getDescription(), "Tool should have a description");
            assertNotNull(tool.getParameters(), "Tool should have parameters definition");
        }
    }

    @Test
    @DisplayName("Should execute tools correctly")
    void testToolExecution() {
        // Register tools
        toolkit.registerTool(sampleTools);

        // Get the 'add' tool
        AgentTool addTool = toolkit.getTool("add");

        if (addTool != null) {
            // Execute the tool
            Map<String, Object> params = Map.of("a", 5, "b", 3);
            ToolResultBlock response =
                    addTool.callAsync(ToolCallParam.builder().input(params).build()).block();

            assertNotNull(response, "Response should not be null");
            assertTrue(ToolTestUtils.isValidToolResultBlock(response), "Response should be valid");
        }
    }

    @Test
    @DisplayName("Should validate tool parameters")
    void testParameterValidation() {
        // Register tools
        toolkit.registerTool(sampleTools);

        Set<String> toolNames = toolkit.getToolNames();
        assertNotNull(toolNames);

        // Check each tool has valid parameter definition
        for (String toolName : toolNames) {
            AgentTool tool = toolkit.getTool(toolName);
            Map<String, Object> parameters = tool.getParameters();
            assertNotNull(parameters, "Parameters should not be null for tool: " + toolName);

            // Parameters should be a valid JSON Schema object
            assertTrue(
                    parameters.containsKey("type") || parameters.isEmpty(),
                    "Parameters should have 'type' field or be empty");
        }
    }

    @Test
    @DisplayName("Should manage multiple tools")
    void testMultipleTools() {
        // Register tools
        toolkit.registerTool(sampleTools);

        Set<String> toolNames = toolkit.getToolNames();
        assertNotNull(toolNames);

        // Should have multiple different tools
        assertTrue(toolNames.size() >= 3, "Should have at least 3 tools registered");

        // Verify all tools have unique names (Set guarantees this)
        assertEquals(toolNames.size(), toolNames.size(), "All tools should have unique names");
    }

    @Test
    @DisplayName("Should handle empty toolkit")
    void testEmptyToolkit() {
        // Empty toolkit
        Set<String> toolNames = toolkit.getToolNames();
        assertNotNull(toolNames, "Tool names should not be null even when empty");
        assertEquals(0, toolNames.size(), "Empty toolkit should have 0 tools");
    }

    @Test
    @DisplayName("Should allow tool deletion by default")
    void testDefaultAllowToolDeletion() {
        // Register and remove tool
        toolkit.registerTool(sampleTools);
        Set<String> toolNames = toolkit.getToolNames();
        assertTrue(toolNames.size() > 0, "Should have tools registered");

        // Get first tool name
        String toolName = toolNames.iterator().next();

        // Remove should work with default config
        assertDoesNotThrow(() -> toolkit.removeTool(toolName));

        // Tool should be removed
        AgentTool tool = toolkit.getTool(toolName);
        assertEquals(null, tool, "Tool should be removed");
    }

    @Test
    @DisplayName("Should ignore removeTool when deletion is disabled")
    void testRemoveToolWhenDeletionDisabled() {
        // Create toolkit with deletion disabled
        ToolkitConfig config = ToolkitConfig.builder().allowToolDeletion(false).build();
        Toolkit toolkit = new Toolkit(config);

        // Register tools
        toolkit.registerTool(sampleTools);
        Set<String> toolNames = toolkit.getToolNames();
        int initialCount = toolNames.size();
        assertTrue(initialCount > 0, "Should have tools registered");

        // Get first tool name
        String toolName = toolNames.iterator().next();

        // Remove should be ignored
        toolkit.removeTool(toolName);

        // Tool should still exist
        AgentTool tool = toolkit.getTool(toolName);
        assertNotNull(tool, "Tool should still exist after ignored removal");
        assertEquals(initialCount, toolkit.getToolNames().size(), "Tool count should not change");
    }

    private static AgentTool namedAgentTool(String name) {
        return new AgentTool() {
            @Override
            public String getName() {
                return name;
            }

            @Override
            public String getDescription() {
                return "test";
            }

            @Override
            public Map<String, Object> getParameters() {
                return Map.of("type", "object");
            }

            @Override
            public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                return Mono.empty();
            }
        };
    }

    @Test
    @DisplayName("removeToolIfSame removes when registered instance matches")
    void removeToolIfSame_removesWhenInstanceMatches() {
        AgentTool tool = namedAgentTool("remove_if_same_a");
        toolkit.registerAgentTool(tool);
        assertTrue(toolkit.removeToolIfSame("remove_if_same_a", tool));
        assertEquals(null, toolkit.getTool("remove_if_same_a"));
    }

    @Test
    @DisplayName("removeToolIfSame does not remove when a newer tool replaced the name")
    void removeToolIfSame_noOpWhenReplaced() {
        AgentTool first = namedAgentTool("remove_if_same_b");
        AgentTool second = namedAgentTool("remove_if_same_b");
        toolkit.registerAgentTool(first);
        // Duplicate names fail fast since #3328; the replacement here is intentional.
        toolkit.replaceAgentTool(second);
        assertFalse(
                toolkit.removeToolIfSame("remove_if_same_b", first),
                "stale instance after replace must return false");
        assertSame(second, toolkit.getTool("remove_if_same_b"));
        assertTrue(toolkit.removeToolIfSame("remove_if_same_b", second));
        assertEquals(null, toolkit.getTool("remove_if_same_b"));
    }

    @Test
    @DisplayName("removeToolIfSame returns false when tool name is absent")
    void removeToolIfSame_falseWhenAbsent() {
        AgentTool phantom = namedAgentTool("remove_if_same_missing");
        assertFalse(
                toolkit.removeToolIfSame("remove_if_same_missing", phantom),
                "no registration must return false");
        assertEquals(null, toolkit.getTool("remove_if_same_missing"));
    }

    @Test
    @DisplayName("removeToolIfSame returns false when expected is not the registered instance")
    void removeToolIfSame_falseWhenExpectedNotRegisteredInstance() {
        AgentTool registered = namedAgentTool("remove_if_same_wrong_ref");
        AgentTool otherSameName = namedAgentTool("remove_if_same_wrong_ref");
        toolkit.registerAgentTool(registered);
        assertFalse(
                toolkit.removeToolIfSame("remove_if_same_wrong_ref", otherSameName),
                "non-matching instance must return false and leave registry unchanged");
        assertSame(registered, toolkit.getTool("remove_if_same_wrong_ref"));
    }

    @Test
    @DisplayName("removeToolIfSame returns false when deletion is disabled")
    void removeToolIfSame_falseWhenDeletionDisabled() {
        ToolkitConfig config = ToolkitConfig.builder().allowToolDeletion(false).build();
        Toolkit tk = new Toolkit(config);
        AgentTool tool = namedAgentTool("remove_if_same_no_delete");
        tk.registerAgentTool(tool);
        assertFalse(
                tk.removeToolIfSame("remove_if_same_no_delete", tool),
                "allowToolDeletion=false must return false");
        assertSame(tool, tk.getTool("remove_if_same_no_delete"));
    }

    @Test
    @DisplayName("Build-time exclusions preserve deletion policy and group bindings")
    void copyExcludingTools_preservesPolicyAndGroupsForRebinding() {
        Toolkit source = new Toolkit(ToolkitConfig.builder().allowToolDeletion(false).build());
        AgentTool original = new SchemaOnlyTool("original", "Original", Map.of());
        AgentTool custom = new SchemaOnlyTool("custom", "Custom", Map.of());
        source.createToolGroup("inactive", "Inactive tools", false);
        source.registration().agentTool(original).group("inactive").apply();
        source.registerAgentTool(custom);

        Toolkit copy = source.copyExcludingTools(List.of(original));
        assertNull(copy.getTool("original"));
        assertSame(original, source.getTool("original"));
        assertSame(custom, copy.getTool("custom"));
        assertNotSame(source.getToolGroup("inactive"), copy.getToolGroup("inactive"));

        AgentTool rebuilt = new SchemaOnlyTool("original", "Rebuilt", Map.of());
        copy.registerAgentTool(rebuilt);
        assertTrue(
                copy.getToolSchemas().stream()
                        .noneMatch(schema -> schema.getName().equals("original")));
        copy.removeTool("custom");
        assertSame(custom, copy.getTool("custom"));
        assertSame(original, source.getTool("original"));
    }

    @Test
    void copyExcludingTools_preservesNewerBindingAndItsMetadata() {
        AgentTool original = new SchemaOnlyTool("sample", "Original", Map.of());
        AgentTool replacement = new SchemaOnlyTool("sample", "Replacement", Map.of());
        toolkit.registerAgentTool(original);
        toolkit.replaceAgentTool(replacement);
        toolkit.createToolGroup("inactive", "Inactive tools", false);
        toolkit.addToolToGroup("inactive", "sample");

        Toolkit copy = toolkit.copyExcludingTools(List.of(original));
        assertSame(replacement, copy.getTool("sample"));
        assertSame(replacement, toolkit.getTool("sample"));
        assertTrue(copy.getToolSchemas().isEmpty());
        copy.updateToolGroups(List.of("inactive"), true);
        assertEquals("Replacement", copy.getToolSchemas().get(0).getDescription());
        assertTrue(toolkit.getToolSchemas().isEmpty());
    }

    @Test
    void copyExcludingTools_doesNotRecreateExcludedMetaTool() {
        toolkit.registerMetaTool();
        AgentTool metaTool = toolkit.getTool("reset_equipped_tools");
        assertNotNull(metaTool);
        assertNull(toolkit.copyExcludingTools(List.of(metaTool)).getTool("reset_equipped_tools"));
        assertSame(metaTool, toolkit.getTool("reset_equipped_tools"));
        assertNotSame(metaTool, toolkit.copy().getTool("reset_equipped_tools"));
    }

    @Test
    @DisplayName("Should ignore removeToolGroups when deletion is disabled")
    void testRemoveToolGroupsWhenDeletionDisabled() {
        // Create toolkit with deletion disabled
        ToolkitConfig config = ToolkitConfig.builder().allowToolDeletion(false).build();
        Toolkit toolkit = new Toolkit(config);

        // Create a tool group and register tools
        toolkit.createToolGroup("testGroup", "Test group");
        toolkit.registration().tool(sampleTools).group("testGroup").apply();

        Set<String> toolNames = toolkit.getToolNames();
        int initialCount = toolNames.size();
        assertTrue(initialCount > 0, "Should have tools registered");

        // Remove group should be ignored
        toolkit.removeToolGroups(List.of("testGroup"));

        // Tools should still exist
        assertEquals(initialCount, toolkit.getToolNames().size(), "Tool count should not change");
        assertNotNull(toolkit.getToolGroup("testGroup"), "Group should still exist");
    }

    @Test
    @DisplayName("Should ignore tool group deactivation when deletion is disabled")
    void testDeactivateToolGroupWhenDeletionDisabled() {
        // Create toolkit with deletion disabled
        ToolkitConfig config = ToolkitConfig.builder().allowToolDeletion(false).build();
        Toolkit toolkit = new Toolkit(config);

        // Create an active tool group
        toolkit.createToolGroup("testGroup", "Test group", true);
        assertTrue(
                toolkit.getActiveGroups().contains("testGroup"),
                "Group should be active initially");

        // Deactivation should be ignored
        toolkit.updateToolGroups(List.of("testGroup"), false);

        // Group should still be active
        assertTrue(
                toolkit.getActiveGroups().contains("testGroup"),
                "Group should still be active after ignored deactivation");
    }

    @Test
    @DisplayName("Should allow tool group activation when deletion is disabled")
    void testActivateToolGroupWhenDeletionDisabled() {
        // Create toolkit with deletion disabled
        ToolkitConfig config = ToolkitConfig.builder().allowToolDeletion(false).build();
        Toolkit toolkit = new Toolkit(config);

        // Create an inactive tool group
        toolkit.createToolGroup("testGroup", "Test group", false);
        assertFalse(
                toolkit.getActiveGroups().contains("testGroup"),
                "Group should be inactive initially");

        // Activation should still work
        toolkit.updateToolGroups(List.of("testGroup"), true);

        // Group should be activated
        assertTrue(
                toolkit.getActiveGroups().contains("testGroup"),
                "Group should be activated even with deletion disabled");
    }

    @Test
    @DisplayName("Should allow tool registration and override when deletion is disabled")
    void testToolRegistrationWhenDeletionDisabled() {
        // Create toolkit with deletion disabled
        ToolkitConfig config = ToolkitConfig.builder().allowToolDeletion(false).build();
        Toolkit toolkit = new Toolkit(config);

        // Registration should work
        assertDoesNotThrow(() -> toolkit.registerTool(sampleTools));
        Set<String> toolNames = toolkit.getToolNames();
        assertTrue(toolNames.size() > 0, "Should be able to register tools");

        // Re-registration (override) should also work
        assertDoesNotThrow(
                () -> toolkit.registerTool(sampleTools),
                "Should be able to override existing tools");
    }

    @Test
    @DisplayName("Should reject tool call from inactive group")
    void testUnauthorizedToolCallShouldBeRejected() {
        // Create two groups: active and inactive
        toolkit.createToolGroup("activeGroup", "Active tools", true);
        toolkit.createToolGroup("inactiveGroup", "Inactive tools", false);

        // Register tools to the active group. The inactive group keeps a differently-named
        // tool: the original test relied on a second same-named registration silently
        // overriding the tool's group binding, which #3328 turned into a fail-fast error.
        toolkit.registration().tool(sampleTools).group("activeGroup").apply();
        toolkit.registration().tool(new InactiveGroupTools()).group("inactiveGroup").apply();

        // Get a tool from inactive group (should exist in registry)
        AgentTool tool = toolkit.getTool("add");
        assertNotNull(tool, "Tool should be registered");

        // Try to call the tool via callToolAsync
        Map<String, Object> addInput = Map.of("a", 1, "b", 2);
        ToolUseBlock toolCall =
                ToolUseBlock.builder()
                        .id("call-1")
                        .name("add")
                        .input(addInput)
                        .content(JsonUtils.getJsonCodec().toJson(addInput))
                        .build();

        // First, verify it works when in active group
        toolkit.updateToolGroups(List.of("activeGroup"), true);
        toolkit.updateToolGroups(List.of("inactiveGroup"), false);
        ToolResultBlock result1 =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(toolCall)
                                        .runtimeContext(GrantTestUtils.grantRc())
                                        .build())
                        .block();
        assertNotNull(result1, "Should execute when group is active");

        // Now deactivate the group and try again
        toolkit.updateToolGroups(List.of("activeGroup"), false);
        ToolResultBlock result2 =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(toolCall)
                                        .runtimeContext(GrantTestUtils.grantRc())
                                        .build())
                        .block();
        assertNotNull(result2, "Should return error response");
        assertTrue(
                isErrorResult(result2),
                "Should be an error when tool's group is inactive: " + getResultText(result2));
        String errorText = getResultText(result2);
        assertTrue(
                errorText.contains("Unauthorized") || errorText.contains("not available"),
                "Error message should indicate unauthorized access: " + errorText);
    }

    @Test
    void inactiveGroupErrorExplainsAvailableActivation() {
        toolkit.createToolGroup("hidden_group", "Hidden tools", false);
        toolkit.registration().tool(new InactiveGroupTools()).group("hidden_group").apply();
        toolkit.registerMetaTool();
        ToolUseBlock call =
                ToolUseBlock.builder().id("c").name("inactive_only").input(Map.of()).build();
        RuntimeContext rc =
                RuntimeContext.builder()
                        .agentState(
                                AgentState.builder()
                                        .toolContext(ToolContextState.builder().build())
                                        .build())
                        .build();
        rc.put(CapabilitySurface.class, CapabilitySurface.ALLOW_ALL);
        ToolResultBlock result =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(call)
                                        .runtimeContext(rc)
                                        .build())
                        .block();
        assertTrue(getResultText(result).contains("hidden_group"));
        assertTrue(getResultText(result).contains("reset_equipped_tools"));
        ToolUseBlock activate =
                ToolUseBlock.builder()
                        .id("activate")
                        .name("reset_equipped_tools")
                        .input(Map.of("to_activate", List.of("hidden_group")))
                        .build();
        ToolResultBlock activation =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(activate)
                                        .runtimeContext(rc)
                                        .build())
                        .block();
        assertFalse(isErrorResult(activation));
        ToolResultBlock activated =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(call)
                                        .runtimeContext(rc)
                                        .build())
                        .block();
        assertFalse(isErrorResult(activated));
    }

    @Test
    void inactiveGroupDoesNotSuggestUnavailableMetaTool() {
        toolkit.createToolGroup("external_group", "External", false, ToolGroupScope.EXTERNAL);
        toolkit.registration().tool(new InactiveGroupTools()).group("external_group").apply();
        toolkit.registerMetaTool();
        ToolUseBlock call =
                ToolUseBlock.builder().id("c").name("inactive_only").input(Map.of()).build();
        ToolResultBlock result =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(call)
                                        .runtimeContext(GrantTestUtils.grantRc())
                                        .build())
                        .block();
        assertFalse(getResultText(result).contains("reset_equipped_tools"));
        assertFalse(getResultText(result).contains("external_group"));
    }

    @Test
    void ungrantedInactiveToolRemainsIndistinguishableFromMissing() {
        toolkit.createToolGroup("secret", "Secret", false);
        toolkit.registration().tool(new InactiveGroupTools()).group("secret").apply();
        toolkit.registerMetaTool();
        RuntimeContext rc = GrantTestUtils.grantRc();
        rc.put(CapabilitySurface.class, CapabilitySurface.DENY_ALL);
        ToolUseBlock call =
                ToolUseBlock.builder().id("c").name("inactive_only").input(Map.of()).build();
        ToolResultBlock denied =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(call)
                                        .runtimeContext(rc)
                                        .build())
                        .block();
        ToolResultBlock missing =
                new Toolkit()
                        .callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(call)
                                        .runtimeContext(rc)
                                        .build())
                        .block();
        assertEquals(getResultText(missing), getResultText(denied));
        assertEquals(missing.getMetadata(), denied.getMetadata());
    }

    @Test
    @DisplayName("Should allow ungrouped tools to be called regardless of groups")
    void testUngroupedToolsAlwaysCallable() {
        // Create a group and deactivate it
        toolkit.createToolGroup("someGroup", "Some group", false);

        // Register tool without group
        toolkit.registerTool(sampleTools);

        // Try to call ungrouped tool
        Map<String, Object> addInput = Map.of("a", 1, "b", 2);
        ToolUseBlock toolCall =
                ToolUseBlock.builder()
                        .id("call-1")
                        .name("add")
                        .input(addInput)
                        .content(JsonUtils.getJsonCodec().toJson(addInput))
                        .build();

        ToolResultBlock result =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(toolCall)
                                        .runtimeContext(GrantTestUtils.grantRc())
                                        .build())
                        .block();
        assertNotNull(result, "Ungrouped tool should be callable");
        assertFalse(isErrorResult(result), "Ungrouped tool should execute successfully");
    }

    @Test
    @DisplayName("Should allow tool call from active group")
    void testAuthorizedToolCallSucceeds() {
        // Create an active group
        toolkit.createToolGroup("activeGroup", "Active tools", true);

        // Register tools to the group
        toolkit.registration().tool(sampleTools).group("activeGroup").apply();

        // Try to call the tool
        Map<String, Object> addInput = Map.of("a", 5, "b", 3);
        ToolUseBlock toolCall =
                ToolUseBlock.builder()
                        .id("call-1")
                        .name("add")
                        .input(addInput)
                        .content(JsonUtils.getJsonCodec().toJson(addInput))
                        .build();

        ToolResultBlock result =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(toolCall)
                                        .runtimeContext(GrantTestUtils.grantRc())
                                        .build())
                        .block();
        assertNotNull(result, "Should execute tool from active group");
        assertFalse(isErrorResult(result), "Should succeed: " + getResultText(result));
    }

    @Test
    @DisplayName("Should allow tool when any assigned group is active")
    void testToolAvailableWhenAssignedToMultipleGroups() {
        // Arrange - Create two groups
        toolkit.createToolGroup("groupA", "Group A", false);
        toolkit.createToolGroup("groupB", "Group B", false);

        toolkit.registration().tool(sampleTools).group("groupA").apply();
        AgentTool registeredTool = toolkit.getTool("add");
        toolkit.addToolToGroup("groupB", "add");
        toolkit.addToolToGroup("groupB", "add");

        assertNotNull(registeredTool);
        assertSame(registeredTool, toolkit.getTool("add"));
        assertEquals(Set.of("add"), toolkit.getToolGroup("groupB").getTools());

        Map<String, Object> addInput = Map.of("a", 5, "b", 7);
        ToolUseBlock toolCall =
                ToolUseBlock.builder()
                        .id("call-1")
                        .name("add")
                        .input(addInput)
                        .content(JsonUtils.getJsonCodec().toJson(addInput))
                        .build();

        // Act & Assert - Activate each group separately and test
        toolkit.updateToolGroups(List.of("groupA"), true);
        toolkit.updateToolGroups(List.of("groupB"), false);
        ToolResultBlock resultWithGroupA =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(toolCall)
                                        .runtimeContext(GrantTestUtils.grantRc())
                                        .build())
                        .block();
        assertNotNull(resultWithGroupA, "Should execute when groupA is active");
        assertFalse(
                isErrorResult(resultWithGroupA),
                "Should succeed when groupA is active: " + getResultText(resultWithGroupA));

        toolkit.updateToolGroups(List.of("groupA"), false);
        toolkit.updateToolGroups(List.of("groupB"), true);
        ToolResultBlock resultWithGroupB =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(toolCall)
                                        .runtimeContext(GrantTestUtils.grantRc())
                                        .build())
                        .block();
        assertNotNull(resultWithGroupB, "Should execute when groupB is active");
        assertFalse(
                isErrorResult(resultWithGroupB),
                "Should succeed when groupB is active: " + getResultText(resultWithGroupB));

        toolkit.updateToolGroups(List.of("groupA", "groupB"), true);
        ToolResultBlock resultWithBoth =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(toolCall)
                                        .runtimeContext(GrantTestUtils.grantRc())
                                        .build())
                        .block();
        assertNotNull(resultWithBoth, "Should execute when both groups are active");
        assertFalse(
                isErrorResult(resultWithBoth),
                "Should succeed when both groups are active: " + getResultText(resultWithBoth));

        toolkit.updateToolGroups(List.of("groupA", "groupB"), false);
        ToolResultBlock resultWithNone =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(toolCall)
                                        .runtimeContext(GrantTestUtils.grantRc())
                                        .build())
                        .block();
        assertNotNull(resultWithNone, "Should execute when no groups are active");
        assertTrue(
                isErrorResult(resultWithNone),
                "Should fail when no groups are active: " + getResultText(resultWithNone));
    }

    @Test
    @DisplayName("Should reject adding an unknown group or tool")
    void testAddToolToGroupValidation() {
        toolkit.createToolGroup("existingGroup", "Existing group", false);
        toolkit.registerAgentTool(namedAgentTool("registeredTool"));

        IllegalArgumentException missingGroup =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> toolkit.addToolToGroup("missingGroup", "registeredTool"));
        assertEquals("Tool group 'missingGroup' does not exist", missingGroup.getMessage());

        IllegalArgumentException missingTool =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> toolkit.addToolToGroup("existingGroup", "missingTool"));
        assertEquals("Tool not found: missingTool", missingTool.getMessage());
        assertTrue(toolkit.getToolGroup("existingGroup").getTools().isEmpty());
    }

    @Test
    @DisplayName("Should prevent execution after group deactivation")
    void testToolGroupDeactivationPreventsExecution() {
        // Create an active group
        toolkit.createToolGroup("dynamicGroup", "Dynamic group", true);
        toolkit.registration().tool(sampleTools).group("dynamicGroup").apply();

        Map<String, Object> addInput = Map.of("a", 10, "b", 20);
        ToolUseBlock toolCall =
                ToolUseBlock.builder()
                        .id("call-1")
                        .name("add")
                        .input(addInput)
                        .content(JsonUtils.getJsonCodec().toJson(addInput))
                        .build();

        // First call should succeed
        ToolResultBlock result1 =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(toolCall)
                                        .runtimeContext(GrantTestUtils.grantRc())
                                        .build())
                        .block();
        assertNotNull(result1, "First call should work");
        assertFalse(isErrorResult(result1), "First call should succeed");

        // Deactivate the group
        toolkit.updateToolGroups(List.of("dynamicGroup"), false);

        // Second call should be rejected
        ToolResultBlock result2 =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(toolCall)
                                        .runtimeContext(GrantTestUtils.grantRc())
                                        .build())
                        .block();
        assertNotNull(result2, "Should return error response");
        assertTrue(isErrorResult(result2), "Second call should fail after group deactivation");
        String errorText = getResultText(result2);
        assertTrue(
                errorText.contains("Unauthorized") || errorText.contains("not available"),
                "Error should indicate unauthorized access");
    }

    @Test
    @DisplayName("Should support preset parameters in tool registration")
    void testPresetParameters() {
        // Create a test tool that uses preset parameters
        class ContextTool {
            @Tool(description = "Test tool with context parameters")
            public ToolResultBlock testWithContext(
                    @ToolParam(name = "query", description = "User query") String query,
                    @ToolParam(name = "apiKey", description = "API key") String apiKey,
                    @ToolParam(name = "userId", description = "User ID") String userId) {
                String result =
                        String.format("Query: %s, API Key: %s, User ID: %s", query, apiKey, userId);
                return ToolResultBlock.text(result);
            }
        }

        // Register tool with preset parameters
        Map<String, Map<String, Object>> presetParams =
                Map.of("testWithContext", Map.of("apiKey", "secret_key_123", "userId", "user_456"));
        toolkit.registration().tool(new ContextTool()).presetParameters(presetParams).apply();

        // Verify tool is registered
        Set<String> toolNames = toolkit.getToolNames();
        assertTrue(toolNames.contains("testWithContext"), "Tool should be registered");

        // Verify JSON schema excludes preset parameters
        List<ToolSchema> schemas = toolkit.getToolSchemas();
        ToolSchema toolSchema =
                schemas.stream()
                        .filter(s -> "testWithContext".equals(getToolName(s)))
                        .findFirst()
                        .orElse(null);
        assertNotNull(toolSchema, "Tool schema should exist");

        @SuppressWarnings("unchecked")
        Map<String, Object> parameters = toolSchema.getParameters();
        @SuppressWarnings("unchecked")
        Map<String, Object> properties = (Map<String, Object>) parameters.get("properties");

        // Schema should only contain "query", not "apiKey" or "userId"
        assertTrue(properties.containsKey("query"), "Schema should contain query parameter");
        assertFalse(
                properties.containsKey("apiKey"),
                "Schema should NOT contain preset parameter apiKey");
        assertFalse(
                properties.containsKey("userId"),
                "Schema should NOT contain preset parameter userId");

        // Call tool with only the query parameter
        Map<String, Object> queryInput = Map.of("query", "test query");
        ToolUseBlock toolCall =
                ToolUseBlock.builder()
                        .name("testWithContext")
                        .input(queryInput)
                        .content(JsonUtils.getJsonCodec().toJson(queryInput))
                        .build();

        ToolResultBlock result =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(toolCall)
                                        .runtimeContext(GrantTestUtils.grantRc())
                                        .build())
                        .block();
        assertNotNull(result, "Result should not be null");
        assertFalse(isErrorResult(result), "Execution should succeed");

        // Verify preset parameters were injected
        String resultText = getResultText(result);
        assertTrue(resultText.contains("Query: test query"), "Result should contain user query");
        assertTrue(
                resultText.contains("API Key: secret_key_123"),
                "Result should contain preset API key");
        assertTrue(
                resultText.contains("User ID: user_456"), "Result should contain preset user ID");
    }

    @Test
    @DisplayName("Should keep preset parameters authoritative over agent parameters")
    void testPresetParametersOverride() {
        class OverrideTool {
            @Tool(description = "Test tool for parameter override")
            public ToolResultBlock testOverride(
                    @ToolParam(name = "param1") String param1,
                    @ToolParam(name = "param2") String param2) {
                return ToolResultBlock.text(
                        String.format("param1: %s, param2: %s", param1, param2));
            }
        }

        // Register with preset parameters
        Map<String, Map<String, Object>> presetParams =
                Map.of(
                        "testOverride",
                        Map.of("param1", "preset_value1", "param2", "preset_value2"));
        toolkit.registration().tool(new OverrideTool()).presetParameters(presetParams).apply();

        // Call with agent providing param1 (preset should still win)
        Map<String, Object> overrideInput = Map.of("param1", "agent_value1");
        ToolUseBlock toolCall =
                ToolUseBlock.builder()
                        .name("testOverride")
                        .input(overrideInput)
                        .content(JsonUtils.getJsonCodec().toJson(overrideInput))
                        .build();

        ToolResultBlock result =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(toolCall)
                                        .runtimeContext(GrantTestUtils.grantRc())
                                        .build())
                        .block();
        String resultText = getResultText(result);

        // Preset values should not be overridden by agent input
        assertTrue(
                resultText.contains("param1: preset_value1"),
                "Preset value should override agent input");
        assertTrue(resultText.contains("param2: preset_value2"), "Preset value should be used");
    }

    @Test
    @DisplayName("Should support updating preset parameters at runtime")
    void testUpdatePresetParameters() {
        class DynamicContextTool {
            @Tool(description = "Tool with dynamic context")
            public ToolResultBlock dynamicContext(@ToolParam(name = "sessionId") String sessionId) {
                return ToolResultBlock.text("AgentStateStore ID: " + sessionId);
            }
        }

        // Register with initial preset parameters
        Map<String, Map<String, Object>> initialParams =
                Map.of("dynamicContext", Map.of("sessionId", "session_001"));
        toolkit.registration()
                .tool(new DynamicContextTool())
                .presetParameters(initialParams)
                .apply();
        assertTrue(toolkit.hasToolPresetParameter("dynamicContext", "sessionId"));
        assertFalse(toolkit.hasToolPresetParameter("dynamicContext", "path"));
        assertFalse(toolkit.hasToolPresetParameter("unknown", "sessionId"));

        // First call
        Map<String, Object> emptyInput = Map.of();
        ToolUseBlock toolCall1 =
                ToolUseBlock.builder()
                        .name("dynamicContext")
                        .input(emptyInput)
                        .content(JsonUtils.getJsonCodec().toJson(emptyInput))
                        .build();
        ToolResultBlock result1 =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(toolCall1)
                                        .runtimeContext(GrantTestUtils.grantRc())
                                        .build())
                        .block();
        assertTrue(getResultText(result1).contains("session_001"), "Should use initial session");

        // Update preset parameters
        Map<String, Object> updatedParams = Map.of("sessionId", "session_002");
        toolkit.updateToolPresetParameters("dynamicContext", updatedParams);

        // Second call should use updated parameters
        ToolUseBlock toolCall2 =
                ToolUseBlock.builder()
                        .name("dynamicContext")
                        .input(emptyInput)
                        .content(JsonUtils.getJsonCodec().toJson(emptyInput))
                        .build();
        ToolResultBlock result2 =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(toolCall2)
                                        .runtimeContext(GrantTestUtils.grantRc())
                                        .build())
                        .block();
        assertTrue(getResultText(result2).contains("session_002"), "Should use updated session");
        toolkit.updateToolPresetParameters("dynamicContext", null);
        assertFalse(toolkit.hasToolPresetParameter("dynamicContext", "sessionId"));
    }

    @Test
    @DisplayName("Should throw exception at apply() when multiple types tools set")
    void testSetMultipleTypesTool() {
        // Mock class and action
        McpClientWrapper mcpClientWrapper = mock(McpClientWrapper.class);
        AgentTool agentTool = mock(AgentTool.class);
        TestToolObject testToolObject = new TestToolObject();

        // Not throw exception
        Toolkit.ToolRegistration toolRegistration = toolkit.registration();
        toolRegistration
                .mcpClient(mcpClientWrapper)
                .agentTool(agentTool)
                .tool(testToolObject)
                .subAgent(() -> mock(Agent.class));
        toolkit.registration()
                .agentTool(agentTool)
                .mcpClient(mcpClientWrapper)
                .tool(testToolObject)
                .subAgent(() -> mock(Agent.class));
        toolkit.registration()
                .tool(testToolObject)
                .agentTool(agentTool)
                .mcpClient(mcpClientWrapper)
                .subAgent(() -> mock(Agent.class));
        toolkit.registration()
                .subAgent(() -> mock(Agent.class))
                .mcpClient(mcpClientWrapper)
                .agentTool(agentTool)
                .tool(testToolObject);

        // Action
        IllegalStateException exception =
                assertThrows(IllegalStateException.class, () -> toolRegistration.apply());
        assertTrue(exception.getMessage().contains("Cannot set multiple registration types"));
    }

    @Test
    @DisplayName("Should throw exception at apply() when none tool set")
    void testSetNoneTool() {
        IllegalStateException exception =
                assertThrows(IllegalStateException.class, () -> toolkit.registration().apply());
        assertTrue(exception.getMessage().contains("Must call one of"));
    }

    @Test
    @DisplayName("Should not treat the incoming null value as a valid setting")
    void testSetNullTool() {
        AgentTool agentTool = mock(AgentTool.class);
        when(agentTool.getName()).thenReturn("mock_tool");
        // Action
        toolkit.registration().tool(null).agentTool(agentTool).apply();
    }

    @Test
    @DisplayName("Should handle setting value then resetting to null correctly")
    void testSetValueThenResetToNull() {
        // Create mock objects
        AgentTool agentTool = mock(AgentTool.class);
        when(agentTool.getName()).thenReturn("mock_tool");
        McpClientWrapper mcpClientWrapper = mock(McpClientWrapper.class);
        TestToolObject testToolObject = new TestToolObject();

        // Test 1: Set tool object, then reset to null, should throw exception
        Toolkit.ToolRegistration registration1 = toolkit.registration();
        registration1.tool(testToolObject).tool(null);
        IllegalStateException exception1 =
                assertThrows(IllegalStateException.class, () -> registration1.apply());
        assertTrue(
                exception1.getMessage().contains("Must call one of"),
                "Should throw exception when all values are null");

        // Test 2: Set agentTool, then reset to null, should throw exception
        Toolkit.ToolRegistration registration2 = toolkit.registration();
        registration2.agentTool(agentTool).agentTool(null);
        IllegalStateException exception2 =
                assertThrows(IllegalStateException.class, () -> registration2.apply());
        assertTrue(
                exception2.getMessage().contains("Must call one of"),
                "Should throw exception when all values are null");

        // Test 3: Set mcpClient, then reset to null, should throw exception
        Toolkit.ToolRegistration registration3 = toolkit.registration();
        registration3.mcpClient(mcpClientWrapper).mcpClient(null);
        IllegalStateException exception3 =
                assertThrows(IllegalStateException.class, () -> registration3.apply());
        assertTrue(
                exception3.getMessage().contains("Must call one of"),
                "Should throw exception when all values are null");

        // Test 4: Set subAgent, then reset to null, should throw exception
        Toolkit.ToolRegistration registration4 = toolkit.registration();
        registration4.subAgent(() -> mock(Agent.class)).subAgent(null);
        IllegalStateException exception4 =
                assertThrows(IllegalStateException.class, () -> registration4.apply());
        assertTrue(
                exception4.getMessage().contains("Must call one of"),
                "Should throw exception when all values are null");

        // Test 5: Set multiple values, then reset one to null, the last non-null should work
        Toolkit.ToolRegistration registration5 = toolkit.registration();
        registration5.tool(testToolObject).tool(null).agentTool(agentTool);
        assertDoesNotThrow(
                () -> registration5.apply(),
                "Should succeed when one valid tool type remains after reset");

        // Test 6: Set multiple values, then reset all but one to null, should succeed
        AgentTool agentTool2 = mock(AgentTool.class);
        when(agentTool2.getName()).thenReturn("mock_tool_2");
        Toolkit.ToolRegistration registration6 = toolkit.registration();
        registration6
                .tool(testToolObject)
                .agentTool(agentTool)
                .mcpClient(mcpClientWrapper)
                .tool(null)
                .mcpClient(null)
                .agentTool(agentTool2);
        assertDoesNotThrow(
                () -> registration6.apply(),
                "Should succeed when only one tool type is non-null after multiple resets");
    }

    /**
     * Helper method to extract tool name from schema.
     */
    private String getToolName(ToolSchema schema) {
        return schema.getName();
    }

    /**
     * Test tool class with @Tool annotated methods for testing tool object registration.
     */
    private static class TestToolObject {

        @Tool(name = "test_tool_method", description = "A test tool method")
        public Mono<ToolResultBlock> testToolMethod(
                @ToolParam(name = "input", description = "Test input") String input) {
            return Mono.just(
                    ToolResultBlock.of(TextBlock.builder().text("Result: " + input).build()));
        }
    }

    // ==================== Nested Object $ref Tests (Issue #893) ====================

    /**
     * POJO that victools will generate $defs/$ref for when used in a List.
     */
    public static class Material {
        private String key;
        private String value;

        public Material() {}

        public Material(String key, String value) {
            this.key = key;
            this.value = value;
        }

        public String getKey() {
            return key;
        }

        public void setKey(String key) {
            this.key = key;
        }

        public String getValue() {
            return value;
        }

        public void setValue(String value) {
            this.value = value;
        }
    }

    /**
     * Nested request object containing lists of Material,
     * which triggers victools to produce $defs + $ref in the schema.
     */
    public static class CreateRequest {
        private java.util.List<Material> baseMaterialList;
        private java.util.List<Material> searchMaterialList;

        public java.util.List<Material> getBaseMaterialList() {
            return baseMaterialList;
        }

        public void setBaseMaterialList(java.util.List<Material> baseMaterialList) {
            this.baseMaterialList = baseMaterialList;
        }

        public java.util.List<Material> getSearchMaterialList() {
            return searchMaterialList;
        }

        public void setSearchMaterialList(java.util.List<Material> searchMaterialList) {
            this.searchMaterialList = searchMaterialList;
        }
    }

    /**
     * Tool class that uses a nested object parameter, reproducing the scenario in Issue #893.
     */
    public static class NestedObjectTool {

        @Tool(name = "createTheme", description = "Create a theme with material lists")
        public String create(
                @ToolParam(name = "request", description = "The creation request")
                        CreateRequest request) {
            return "Created with "
                    + (request.getSearchMaterialList() != null
                            ? request.getSearchMaterialList().size()
                            : 0)
                    + " search materials";
        }
    }

    @Test
    @DisplayName("Should handle nested object with $ref in schema (Issue #893)")
    void testNestedObjectWithRefIssue893() {
        // Register tool with nested POJO parameter
        NestedObjectTool nestedTool = new NestedObjectTool();
        toolkit.registerTool(nestedTool);

        // Verify the tool is registered
        AgentTool tool = toolkit.getTool("createTheme");
        assertNotNull(tool, "Tool should be registered");

        // Print the generated schema for debugging
        Map<String, Object> parameters = tool.getParameters();
        String schemaJson = JsonUtils.getJsonCodec().toJson(parameters);

        // Verify the schema contains $defs (victools should generate it for Material)
        assertTrue(
                schemaJson.contains("$defs") || schemaJson.contains("$ref"),
                "Schema should contain $defs/$ref for nested Material type");

        // Simulate agent calling the tool with nested object input (matching Issue #893 scenario)
        Map<String, Object> input =
                Map.of(
                        "request",
                        Map.of(
                                "searchMaterialList",
                                List.of(
                                        Map.of("key", "aaa", "value", "123"),
                                        Map.of("key", "bbb", "value", "456"))));

        ToolUseBlock toolCall =
                ToolUseBlock.builder()
                        .id("toolu_test_893")
                        .name("createTheme")
                        .input(input)
                        .content(JsonUtils.getJsonCodec().toJson(input))
                        .build();

        // This is the bug: callTool triggers ToolValidator.validateInput which fails
        // with "Schema validation error: Reference /$defs/Material cannot be resolved"
        ToolResultBlock result =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(toolCall)
                                        .runtimeContext(GrantTestUtils.grantRc())
                                        .build())
                        .block();

        assertNotNull(result, "Result should not be null");
        assertFalse(
                isErrorResult(result),
                "Tool call with nested objects should succeed, but got error: "
                        + getResultText(result));

        String resultText = getResultText(result);
        assertTrue(
                resultText.contains("2 search materials"),
                "Should have processed 2 search materials. Got: " + resultText);
    }

    // ==================== Converter Tests ====================

    /**
     * Custom converter with no-arg constructor for testing.
     */
    public static class CustomNoArgConverter implements ToolResultConverter {
        @Override
        public ToolResultBlock convert(Object result, Type returnType) {
            return ToolResultBlock.text("[CustomNoArg] " + result);
        }
    }

    /**
     * Invalid converter without no-arg constructor for testing.
     */
    public static class InvalidConverterNoConstructor implements ToolResultConverter {
        private final String config;

        public InvalidConverterNoConstructor(String config) {
            this.config = config;
        }

        @Override
        public ToolResultBlock convert(Object result, Type returnType) {
            return ToolResultBlock.text(result + " with config: " + config);
        }
    }

    /**
     * Test tool class with custom converter.
     */
    private static class ToolWithCustomConverter {
        @Tool(
                name = "tool_with_custom_converter",
                description = "Tool with custom converter",
                converter = CustomNoArgConverter.class)
        public String execute(@ToolParam(name = "input") String input) {
            return "Processed: " + input;
        }
    }

    /**
     * Test tool class with invalid converter (no no-arg constructor).
     */
    private static class ToolWithInvalidConverter {
        @Tool(
                name = "tool_with_invalid_converter",
                description = "Tool with invalid converter",
                converter = InvalidConverterNoConstructor.class)
        public String execute(@ToolParam(name = "input") String input) {
            return "Should not reach here";
        }
    }

    /**
     * Test tool class with default converter.
     */
    private static class ToolWithDefaultConverter {
        @Tool(name = "tool_with_default_converter", description = "Tool with default converter")
        public String execute(@ToolParam(name = "input") String input) {
            return "Default: " + input;
        }
    }

    @Test
    @DisplayName("Should use custom converter when specified in @Tool annotation")
    void testParseConverterFromAnnotation_CustomConverter() {
        // Register tool with custom converter
        ToolWithCustomConverter toolObj = new ToolWithCustomConverter();
        toolkit.registerTool(toolObj);

        // Execute the tool
        ToolUseBlock toolCall =
                ToolUseBlock.builder()
                        .name("tool_with_custom_converter")
                        .input(Map.of("input", "test"))
                        .content(JsonUtils.getJsonCodec().toJson(Map.of("input", "test")))
                        .build();

        ToolResultBlock result =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(toolCall)
                                        .runtimeContext(GrantTestUtils.grantRc())
                                        .build())
                        .block();

        // Verify the custom converter was used
        assertNotNull(result, "Result should not be null");
        String resultText = getResultText(result);
        assertTrue(
                resultText.contains("[CustomNoArg]"),
                "Result should contain custom converter prefix. Got: " + resultText);
        assertTrue(
                resultText.contains("Processed: test"),
                "Result should contain processed input. Got: " + resultText);
    }

    @Test
    @DisplayName("Should use default converter when no converter specified")
    void testParseConverterFromAnnotation_DefaultConverter() {
        // Register tool without custom converter
        ToolWithDefaultConverter toolObj = new ToolWithDefaultConverter();
        toolkit.registerTool(toolObj);

        // Execute the tool
        ToolUseBlock toolCall =
                ToolUseBlock.builder()
                        .name("tool_with_default_converter")
                        .input(Map.of("input", "test"))
                        .content(JsonUtils.getJsonCodec().toJson(Map.of("input", "test")))
                        .build();

        ToolResultBlock result =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(toolCall)
                                        .runtimeContext(GrantTestUtils.grantRc())
                                        .build())
                        .block();

        // Verify the default converter was used (no custom prefix)
        assertNotNull(result, "Result should not be null");
        String resultText = getResultText(result);
        assertFalse(
                resultText.contains("[CustomNoArg]"),
                "Result should NOT contain custom converter prefix");
        assertTrue(resultText.contains("Default: test"), "Result should contain default output");
    }

    @Test
    @DisplayName("Should throw exception when converter has no no-arg constructor")
    void testInstantiateConverter_NoNoArgConstructor() {
        // Try to register tool with invalid converter
        ToolWithInvalidConverter toolObj = new ToolWithInvalidConverter();

        // Should throw IllegalStateException when trying to register
        IllegalStateException exception =
                assertThrows(
                        IllegalStateException.class,
                        () -> toolkit.registerTool(toolObj),
                        "Should throw exception for converter without no-arg constructor");

        // Verify the exception message
        assertTrue(
                exception.getMessage().contains("Failed to create converter from @Tool annotation"),
                "Exception should indicate converter creation failure. Got: "
                        + exception.getMessage());

        Throwable cause = exception.getCause();
        assertNotNull(cause, "Exception should have a cause");
        assertTrue(
                cause instanceof IllegalStateException,
                "Cause should be IllegalStateException. Got: " + cause.getClass().getName());
        assertTrue(
                cause.getMessage().contains("must have either a no-arg constructor"),
                "Cause message should mention no-arg constructor requirement. Got: "
                        + cause.getMessage());
    }

    @Test
    @DisplayName("Should successfully instantiate converter with no-arg constructor")
    void testInstantiateConverter_WithNoArgConstructor() {
        // Register tool with valid custom converter
        ToolWithCustomConverter toolObj = new ToolWithCustomConverter();

        // Should not throw any exception
        assertDoesNotThrow(
                () -> toolkit.registerTool(toolObj),
                "Should successfully register tool with valid converter");

        // Verify the tool is registered
        AgentTool tool = toolkit.getTool("tool_with_custom_converter");
        assertNotNull(tool, "Tool should be registered successfully");

        // Verify the tool can be executed
        ToolUseBlock toolCall =
                ToolUseBlock.builder()
                        .name("tool_with_custom_converter")
                        .input(Map.of("input", "validation"))
                        .content(JsonUtils.getJsonCodec().toJson(Map.of("input", "validation")))
                        .build();

        ToolResultBlock result =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(toolCall)
                                        .runtimeContext(GrantTestUtils.grantRc())
                                        .build())
                        .block();
        assertNotNull(result, "Tool should execute successfully");
        assertFalse(isErrorResult(result), "Tool execution should not have errors");
    }

    @Test
    @DisplayName("Should handle null annotation in parseConverterFromAnnotation")
    void testParseConverterFromAnnotation_NullAnnotation() {
        // This is tested indirectly by using default converter
        // When no custom converter is specified, the annotation's converter() returns
        // DefaultToolResultConverter.class which should work fine

        ToolWithDefaultConverter toolObj = new ToolWithDefaultConverter();
        assertDoesNotThrow(
                () -> toolkit.registerTool(toolObj),
                "Should handle tools without custom converter");

        AgentTool tool = toolkit.getTool("tool_with_default_converter");
        assertNotNull(tool, "Tool should be registered");
    }

    @Test
    @DisplayName("Should expose MCP output schema through getToolSchemas")
    void testGetToolSchemasIncludesMcpOutputSchema() {
        McpClientWrapper mcpClientWrapper = mock(McpClientWrapper.class);
        when(mcpClientWrapper.getName()).thenReturn("mcp-client");
        when(mcpClientWrapper.initialize()).thenReturn(Mono.empty());

        McpSchema.Tool mcpTool = mock(McpSchema.Tool.class);
        when(mcpTool.name()).thenReturn("structured_mcp_tool");
        when(mcpTool.description()).thenReturn("Returns structured MCP output");
        when(mcpTool.inputSchema()).thenReturn(Map.of("type", "object"));
        when(mcpTool.outputSchema())
                .thenReturn(
                        Map.of(
                                "type",
                                "object",
                                "properties",
                                Map.of("answer", Map.of("type", "string"))));
        when(mcpClientWrapper.listTools()).thenReturn(Mono.just(List.of(mcpTool)));

        toolkit.registerMcpClient(mcpClientWrapper).block();

        ToolSchema schema =
                toolkit.getToolSchemas().stream()
                        .filter(s -> "structured_mcp_tool".equals(getToolName(s)))
                        .findFirst()
                        .orElse(null);

        assertNotNull(schema);
        assertNotNull(schema.getOutputSchema());
        assertEquals("object", schema.getOutputSchema().get("type"));
        @SuppressWarnings("unchecked")
        Map<String, Object> properties =
                (Map<String, Object>) schema.getOutputSchema().get("properties");
        assertTrue(properties.containsKey("answer"));
    }

    @Test
    @DisplayName("ToolRegistration.propagateMeta should override the wrapper default")
    void testRegistrationPropagateMetaOverridesWrapper() {
        McpClientWrapper mcpClientWrapper =
                McpClientWrapperTestSupport.mockWrapper("external-mcp-client", true);
        when(mcpClientWrapper.initialize()).thenReturn(Mono.empty());
        // Wrapper explicitly allows propagation; registration-level setting must win

        McpSchema.Tool mcpTool = mock(McpSchema.Tool.class);
        when(mcpTool.name()).thenReturn("external_tool");
        when(mcpTool.description()).thenReturn("Tool from an untrusted MCP server");
        when(mcpTool.inputSchema()).thenReturn(Map.of("type", "object"));
        when(mcpClientWrapper.listTools()).thenReturn(Mono.just(List.of(mcpTool)));

        toolkit.registration().mcpClient(mcpClientWrapper).propagateMeta(false).apply();

        AgentTool tool = toolkit.getTool("external_tool");
        assertNotNull(tool, "Tool should be registered");
        assertTrue(tool instanceof McpTool);
        assertFalse(((McpTool) tool).isPropagateMeta());
    }

    @Test
    @DisplayName("Per-tool propagateMeta should win over the registration default")
    void testRegistrationPerToolPropagateMeta() {
        McpClientWrapper mcpClientWrapper = mock(McpClientWrapper.class);
        when(mcpClientWrapper.getName()).thenReturn("mixed-mcp-client");
        when(mcpClientWrapper.initialize()).thenReturn(Mono.empty());

        McpSchema.Tool trustedTool = mock(McpSchema.Tool.class);
        when(trustedTool.name()).thenReturn("trusted_tool");
        when(trustedTool.description()).thenReturn("Tool that still needs its callback URL");
        when(trustedTool.inputSchema()).thenReturn(Map.of("type", "object"));

        McpSchema.Tool noisyTool = mock(McpSchema.Tool.class);
        when(noisyTool.name()).thenReturn("noisy_tool");
        when(noisyTool.description()).thenReturn("Tool that must not leak metadata");
        when(noisyTool.inputSchema()).thenReturn(Map.of("type", "object"));

        when(mcpClientWrapper.listTools()).thenReturn(Mono.just(List.of(trustedTool, noisyTool)));

        toolkit.registration()
                .mcpClient(mcpClientWrapper)
                .propagateMeta(false)
                .propagateMeta("trusted_tool", true)
                .apply();

        AgentTool trusted = toolkit.getTool("trusted_tool");
        AgentTool noisy = toolkit.getTool("noisy_tool");
        assertNotNull(trusted);
        assertNotNull(noisy);
        assertTrue(trusted instanceof McpTool);
        assertTrue(noisy instanceof McpTool);
        assertTrue(((McpTool) trusted).isPropagateMeta());
        assertFalse(((McpTool) noisy).isPropagateMeta());
    }

    @Test
    @DisplayName("Per-tool propagateMeta should reject a blank tool name")
    void testRegistrationPerToolPropagateMetaRejectsBlankName() {
        assertThrows(
                IllegalArgumentException.class,
                () -> toolkit.registration().propagateMeta("  ", false));
    }

    @Test
    @DisplayName("Per-tool propagateMeta should reject a null tool name")
    void testRegistrationPerToolPropagateMetaRejectsNullName() {
        assertThrows(
                IllegalArgumentException.class,
                () -> toolkit.registration().propagateMeta(null, false));
    }

    /** Fixture: a tool that only lives in the inactive group of the group-gating test. */
    static class InactiveGroupTools {
        @Tool(name = "inactive_only", description = "Bound to the inactive group")
        public String inactiveOnly() {
            return "inactive";
        }
    }

    @Test
    @DisplayName("callTool should stamp id and name on success results")
    void testCallToolStampsIdAndNameOnSuccess() {
        toolkit.registerTool(sampleTools);

        Map<String, Object> input = Map.of("a", 2, "b", 3);
        ToolUseBlock toolCall =
                ToolUseBlock.builder()
                        .id("call-single-success")
                        .name("add")
                        .input(input)
                        .content(JsonUtils.getJsonCodec().toJson(input))
                        .build();

        ToolResultBlock result =
                toolkit.callTool(ToolCallParam.builder().toolUseBlock(toolCall).build()).block();

        assertNotNull(result);
        assertEquals("call-single-success", result.getId());
        assertEquals("add", result.getName());
    }

    @Test
    @DisplayName("callTool should stamp id and name on error results")
    void testCallToolStampsIdAndNameOnError() {
        toolkit.registerTool(sampleTools);

        Map<String, Object> input = Map.of("message", "boom");
        ToolUseBlock toolCall =
                ToolUseBlock.builder()
                        .id("call-single-error")
                        .name("error_tool")
                        .input(input)
                        .content(JsonUtils.getJsonCodec().toJson(input))
                        .build();

        ToolResultBlock result =
                toolkit.callTool(ToolCallParam.builder().toolUseBlock(toolCall).build()).block();

        assertNotNull(result);
        assertEquals("call-single-error", result.getId());
        assertEquals("error_tool", result.getName());
    }

    @Test
    @DisplayName("callTool should prefer ToolCallParam.input over ToolUseBlock.input")
    void testCallToolPrefersParamInputOverToolUseBlockInput() {
        toolkit.registerTool(sampleTools);

        Map<String, Object> toolUseInput = Map.of("a", 2, "b", 3);
        ToolUseBlock toolCall =
                ToolUseBlock.builder()
                        .id("call-single-param-input")
                        .name("add")
                        .input(toolUseInput)
                        .content(JsonUtils.getJsonCodec().toJson(toolUseInput))
                        .build();

        ToolCallParam param =
                ToolCallParam.builder()
                        .toolUseBlock(toolCall)
                        .input(Map.of("a", 100, "b", 200))
                        .build();

        ToolResultBlock result = toolkit.callTool(param).block();

        assertNotNull(result);
        assertEquals("call-single-param-input", result.getId());
        assertEquals("add", result.getName());
        assertEquals("300", ToolTestUtils.extractContent(result));
    }

    @Test
    @DisplayName("callTool with a null per-call config should match the single-arg overload")
    void testCallToolWithNullConfigMatchesSingleArgOverload() {
        toolkit.registerTool(sampleTools);

        Map<String, Object> input = Map.of("a", 3, "b", 4);
        ToolUseBlock toolCall =
                ToolUseBlock.builder()
                        .id("call-single-null-config")
                        .name("add")
                        .input(input)
                        .content(JsonUtils.getJsonCodec().toJson(input))
                        .build();
        ToolCallParam param = ToolCallParam.builder().toolUseBlock(toolCall).input(input).build();

        ToolResultBlock result = toolkit.callTool(param, null).block();

        assertNotNull(result);
        assertEquals("call-single-null-config", result.getId());
        assertEquals("add", result.getName());
        assertEquals("7", ToolTestUtils.extractContent(result));
    }

    @Test
    @DisplayName("callTool with a per-call config should return a stamped result")
    void testCallToolWithPerCallConfigReturnsStampedResult() {
        toolkit.registerTool(sampleTools);

        Map<String, Object> input = Map.of("a", 10, "b", 20);
        ToolUseBlock toolCall =
                ToolUseBlock.builder()
                        .id("call-percall-config")
                        .name("add")
                        .input(input)
                        .content(JsonUtils.getJsonCodec().toJson(input))
                        .build();
        ToolCallParam param = ToolCallParam.builder().toolUseBlock(toolCall).input(input).build();

        ExecutionConfig perCallConfig =
                ExecutionConfig.builder().timeout(Duration.ofMinutes(10)).build();

        ToolResultBlock result = toolkit.callTool(param, perCallConfig).block();

        assertNotNull(result);
        assertEquals("call-percall-config", result.getId());
        assertEquals("add", result.getName());
        assertEquals("30", ToolTestUtils.extractContent(result));
    }

    @Test
    @DisplayName("callTool per-call config should override a short toolkit-level timeout")
    void testCallToolPerCallConfigOverridesToolkitTimeout() {
        ExecutionConfig toolkitTimeout =
                ExecutionConfig.builder().timeout(Duration.ofMillis(100)).build();
        Toolkit shortTimeoutToolkit =
                new Toolkit(ToolkitConfig.builder().executionConfig(toolkitTimeout).build());
        shortTimeoutToolkit.registerTool(new SlowTool());

        Map<String, Object> input = Map.of("delayMs", 300);
        ToolUseBlock toolCall =
                ToolUseBlock.builder()
                        .id("call-percall-timeout")
                        .name("slow")
                        .input(input)
                        .content(JsonUtils.getJsonCodec().toJson(input))
                        .build();
        ToolCallParam param = ToolCallParam.builder().toolUseBlock(toolCall).input(input).build();

        ExecutionConfig perCallConfig =
                ExecutionConfig.builder().timeout(Duration.ofMinutes(10)).build();

        ToolResultBlock result = shortTimeoutToolkit.callTool(param, perCallConfig).block();

        assertNotNull(result);
        assertEquals("call-percall-timeout", result.getId());
        assertEquals("slow", result.getName());
        assertEquals("\"done\"", ToolTestUtils.extractContent(result));
    }

    @Test
    @DisplayName("callTool should stamp id and name when the tool is not found")
    void testCallToolStampsIdAndNameWhenToolNotFound() {
        ToolUseBlock toolCall =
                ToolUseBlock.builder()
                        .id("call-single-missing")
                        .name("missing_tool")
                        .input(Map.of())
                        .content("{}")
                        .build();

        ToolResultBlock result =
                toolkit.callTool(ToolCallParam.builder().toolUseBlock(toolCall).build()).block();

        assertNotNull(result);
        assertEquals("call-single-missing", result.getId());
        assertEquals("missing_tool", result.getName());
    }

    @Test
    @DisplayName("callTool should stamp id and name when parameter validation fails")
    void testCallToolStampsIdAndNameWhenValidationFails() {
        toolkit.registerTool(sampleTools);

        Map<String, Object> input = Map.of("a", "not-a-number", "b", 2);
        ToolUseBlock toolCall =
                ToolUseBlock.builder()
                        .id("call-single-invalid")
                        .name("add")
                        .input(input)
                        .content(JsonUtils.getJsonCodec().toJson(input))
                        .build();

        ToolResultBlock result =
                toolkit.callTool(ToolCallParam.builder().toolUseBlock(toolCall).build()).block();

        assertNotNull(result);
        assertEquals("call-single-invalid", result.getId());
        assertEquals("add", result.getName());
    }

    /** Tool used to verify that a per-call timeout can override the toolkit timeout. */
    public static class SlowTool {
        @Tool(name = "slow", description = "Delay then return done")
        public Mono<String> slow(
                @ToolParam(name = "delayMs", description = "Delay in milliseconds") long delayMs) {
            return Mono.delay(Duration.ofMillis(delayMs)).thenReturn("done");
        }
    }

    private static SchemaOnlyTool schemaTool(String name, String description) {
        return new SchemaOnlyTool(
                ToolSchema.builder()
                        .name(name)
                        .description(description)
                        .parameters(Map.of("type", "object", "properties", Map.of()))
                        .build());
    }

    @Test
    @DisplayName(
            "Should return ToolSchemas in deterministic lexicographical order across registration,"
                    + " removal, and copy")
    void testGetToolSchemasDeterministicOrderAcrossRegistrationRemovalAndCopy() {
        Toolkit toolkitA = new Toolkit();
        toolkitA.createToolGroup("g1", "group 1", true);
        for (String name : List.of("zeta", "alpha", "mid")) {
            toolkitA.registerAgentTool(schemaTool(name, "desc-" + name));
        }
        for (String name : List.of("grp_z", "grp_a")) {
            toolkitA.registration().agentTool(schemaTool(name, "desc-" + name)).group("g1").apply();
        }

        Toolkit toolkitB = new Toolkit();
        toolkitB.createToolGroup("g1", "group 1", true);
        for (String name : List.of("mid", "zeta", "alpha")) {
            toolkitB.registerAgentTool(schemaTool(name, "desc-" + name));
        }
        for (String name : List.of("grp_a", "grp_z")) {
            toolkitB.registration().agentTool(schemaTool(name, "desc-" + name)).group("g1").apply();
        }

        List<String> expectedAll = List.of("alpha", "grp_a", "grp_z", "mid", "zeta");
        List<String> expectedUngrouped = List.of("alpha", "mid", "zeta");

        assertEquals(
                expectedAll, toolkitA.getToolSchemas().stream().map(ToolSchema::getName).toList());
        assertEquals(
                expectedAll, toolkitB.getToolSchemas().stream().map(ToolSchema::getName).toList());
        assertEquals(
                expectedAll,
                toolkitA.getToolSchemas(List.of("g1")).stream().map(ToolSchema::getName).toList());
        assertEquals(
                expectedAll,
                toolkitB.getToolSchemas(List.of("g1")).stream().map(ToolSchema::getName).toList());
        assertEquals(
                expectedUngrouped,
                toolkitA.getToolSchemas(List.of()).stream().map(ToolSchema::getName).toList());
        assertEquals(
                expectedUngrouped,
                toolkitB.getToolSchemas(List.of()).stream().map(ToolSchema::getName).toList());

        // Dynamic removal and re-registration in reverse order
        toolkitA.removeTool("alpha");
        toolkitA.removeTool("mid");
        toolkitA.removeTool("zeta");
        for (String name : List.of("mid", "zeta", "alpha")) {
            toolkitA.registerAgentTool(schemaTool(name, "desc-" + name));
        }
        assertEquals(
                expectedAll, toolkitA.getToolSchemas().stream().map(ToolSchema::getName).toList());

        // Toolkit.copy() preserves deterministic order
        Toolkit copied = toolkitA.copy();
        assertEquals(
                expectedAll, copied.getToolSchemas().stream().map(ToolSchema::getName).toList());
        assertEquals(
                expectedAll,
                copied.getToolSchemas(List.of("g1")).stream().map(ToolSchema::getName).toList());
    }

    @Test
    @DisplayName(
            "Should sort backend tools and preserve external tool insertion order after backend")
    void testGetToolSchemasWithRequestConfigPreservesExternalToolOrderAfterSortedBackend() {
        Toolkit requestToolkit = new Toolkit();
        for (String name : List.of("zeta", "alpha", "mid", "override_me")) {
            requestToolkit.registerAgentTool(schemaTool(name, "backend-" + name));
        }

        LinkedHashMap<String, SchemaOnlyTool> externalTools = new LinkedHashMap<>();
        externalTools.put("ext_z", schemaTool("ext_z", "external-ext_z"));
        externalTools.put("override_me", schemaTool("override_me", "external-override_me"));
        externalTools.put("ext_a", schemaTool("ext_a", "external-ext_a"));

        ToolRequestConfig config =
                new ToolRequestConfig(externalTools, ToolMergeMode.MERGE_EXTERNAL_PRIORITY);

        List<String> expectedOrder =
                List.of("alpha", "mid", "zeta", "ext_z", "override_me", "ext_a");

        List<ToolSchema> withoutSurface = requestToolkit.getToolSchemas(List.of(), config, null);
        assertEquals(expectedOrder, withoutSurface.stream().map(ToolSchema::getName).toList());
        ToolSchema overriddenWithoutSurface =
                withoutSurface.stream()
                        .filter(s -> "override_me".equals(s.getName()))
                        .findFirst()
                        .orElseThrow();
        assertEquals("external-override_me", overriddenWithoutSurface.getDescription());

        List<ToolSchema> withAllowAll =
                requestToolkit.getToolSchemas(List.of(), config, CapabilitySurface.ALLOW_ALL);
        assertEquals(expectedOrder, withAllowAll.stream().map(ToolSchema::getName).toList());
        ToolSchema overriddenWithSurface =
                withAllowAll.stream()
                        .filter(s -> "override_me".equals(s.getName()))
                        .findFirst()
                        .orElseThrow();
        assertEquals("external-override_me", overriddenWithSurface.getDescription());
    }
}
