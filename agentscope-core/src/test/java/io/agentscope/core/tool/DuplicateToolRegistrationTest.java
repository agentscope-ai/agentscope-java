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
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.agentscope.core.tool.mcp.McpTool;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/**
 * Regression tests for issue #3328: registering a tool whose name is already bound to a different
 * tool must fail fast instead of silently replacing it (including MCP tools shadowing local
 * tools), while intentional replacement stays available through an explicit API.
 */
@Tag("unit")
@DisplayName("Duplicate tool registration (issue #3328)")
class DuplicateToolRegistrationTest {

    private Toolkit toolkit;

    @BeforeEach
    void setUp() {
        toolkit = new Toolkit();
    }

    static class LocalTools {
        @Tool(name = "dup", description = "local version")
        public String dup(@ToolParam(name = "x", description = "x") String x) {
            return "LOCAL " + x;
        }
    }

    static class OtherTools {
        @Tool(name = "dup", description = "remote version")
        public String dup(@ToolParam(name = "y", description = "y") String y) {
            return "REMOTE " + y;
        }
    }

    /** One object declaring two different methods under the same tool name. */
    static class SelfClashingTools {
        @Tool(name = "dup", description = "first method")
        public String first(@ToolParam(name = "a", description = "a") String a) {
            return a;
        }

        @Tool(name = "dup", description = "second method")
        public String second(@ToolParam(name = "b", description = "b") String b) {
            return b;
        }
    }

    static AgentTool simpleTool(String name, String description) {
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
                return Map.of("type", "object", "properties", Map.of());
            }

            @Override
            public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                return Mono.just(ToolResultBlock.text(description));
            }
        };
    }

    private McpClientWrapper mcpWrapperServing(String clientName, String toolName) {
        McpClientWrapper wrapper = mock(McpClientWrapper.class);
        when(wrapper.getName()).thenReturn(clientName);
        when(wrapper.initialize()).thenReturn(Mono.empty());
        McpSchema.Tool mcpTool = mock(McpSchema.Tool.class);
        when(mcpTool.name()).thenReturn(toolName);
        when(mcpTool.description()).thenReturn("mcp " + toolName);
        when(mcpTool.inputSchema()).thenReturn(Map.of("type", "object", "properties", Map.of()));
        when(wrapper.listTools()).thenReturn(Mono.just(List.of(mcpTool)));
        return wrapper;
    }

    @Test
    @DisplayName("Duplicate name from a different tool object fails fast")
    void differentToolSameNameThrows() {
        toolkit.registerTool(new LocalTools());

        IllegalStateException ex =
                assertThrows(
                        IllegalStateException.class, () -> toolkit.registerTool(new OtherTools()));

        // The message names both tools so the conflict is diagnosable, plus the escape hatches.
        assertTrue(ex.getMessage().contains("dup"), ex.getMessage());
        assertTrue(ex.getMessage().contains("local version"), ex.getMessage());
        assertTrue(ex.getMessage().contains("remote version"), ex.getMessage());
        assertTrue(ex.getMessage().contains("replaceAgentTool"), ex.getMessage());
        assertTrue(ex.getMessage().contains("toolNamePrefix"), ex.getMessage());

        // The original registration must stay intact (no partial mutation).
        assertEquals("local version", toolkit.getTool("dup").getDescription());
    }

    @Test
    @DisplayName("Re-registering the same tool object is an idempotent refresh")
    void sameToolObjectReregistrationAllowed() {
        LocalTools source = new LocalTools();
        toolkit.registerTool(source);
        assertDoesNotThrow(() -> toolkit.registerTool(source));
        assertEquals("local version", toolkit.getTool("dup").getDescription());
    }

    @Test
    void sameReflectiveSourceRefreshesThroughDirectRegistration() {
        LocalTools source = new LocalTools();
        Toolkit other = new Toolkit();
        toolkit.registerTool(source);
        other.registerTool(source);
        AgentTool incoming = other.getTool("dup");
        assertNotSame(toolkit.getTool("dup"), incoming);

        toolkit.registerAgentTool(incoming);
        assertSame(incoming, toolkit.getTool("dup"));
        toolkit.registerTool(source);
        toolkit.registerTool((Object) incoming);
        assertSame(incoming, toolkit.getTool("dup"));
    }

    @Test
    void sourceQueryReturnsOnlyCurrentBindingsOfTheExactClass() {
        toolkit.registerTool(new LocalTools());
        AgentTool annotated = toolkit.getTool("dup");
        assertEquals(List.of(annotated), toolkit.getToolsFromSource(LocalTools.class));
        assertTrue(toolkit.getToolsFromSource(Object.class).isEmpty());
        toolkit.replaceAgentTool(simpleTool("dup", "replacement"));
        assertTrue(toolkit.getToolsFromSource(LocalTools.class).isEmpty());
    }

    @Test
    void prefixCollisionWithinOneMcpWrapperPreservesOriginalTool() {
        McpClientWrapper wrapper = mcpWrapperServing("prefix-client", "x_a");
        toolkit.registration().mcpClient(wrapper).apply();
        AgentTool original = toolkit.getTool("x_a");
        Map<String, Object> schema = original.getParameters();
        McpSchema.Tool incoming = mock(McpSchema.Tool.class);
        when(incoming.name()).thenReturn("a");
        when(incoming.inputSchema())
                .thenReturn(
                        Map.of(
                                "type",
                                "object",
                                "properties",
                                Map.of("incoming", Map.of("type", "string"))));
        when(wrapper.listTools()).thenReturn(Mono.just(List.of(incoming)));

        assertThrows(
                IllegalStateException.class,
                () -> toolkit.registration().mcpClient(wrapper).mcpToolNamePrefix("x_").apply());
        assertSame(original, toolkit.getTool("x_a"));
        assertEquals(schema, toolkit.getTool("x_a").getParameters());
        when(wrapper.callTool(
                        org.mockito.ArgumentMatchers.eq("x_a"),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any()))
                .thenReturn(
                        Mono.just(
                                McpSchema.CallToolResult.builder()
                                        .content(List.of())
                                        .isError(false)
                                        .build()));
        toolkit.getTool("x_a").callAsync(ToolCallParam.builder().input(Map.of()).build()).block();
        verify(wrapper)
                .callTool(
                        org.mockito.ArgumentMatchers.eq("x_a"),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any());
        verify(wrapper, never())
                .callTool(
                        org.mockito.ArgumentMatchers.eq("a"),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("Registering the same AgentTool instance twice is allowed")
    void sameInstanceTwiceAllowed() {
        AgentTool tool = simpleTool("dup", "only one");
        toolkit.registerAgentTool(tool);
        assertDoesNotThrow(() -> toolkit.registerAgentTool(tool));
        assertSame(tool, toolkit.getTool("dup"));
    }

    @Test
    @DisplayName("Different AgentTool instances sharing a name fail fast")
    void differentInstancesSameNameThrows() {
        AgentTool first = simpleTool("dup", "first");
        AgentTool second = simpleTool("dup", "second");
        toolkit.registerAgentTool(first);

        IllegalStateException ex =
                assertThrows(IllegalStateException.class, () -> toolkit.registerAgentTool(second));
        assertTrue(ex.getMessage().contains("first"), ex.getMessage());
        assertTrue(ex.getMessage().contains("second"), ex.getMessage());
        assertSame(first, toolkit.getTool("dup"));
    }

    @Test
    @DisplayName("replaceAgentTool overrides intentionally")
    void replaceAgentToolOverrides() {
        AgentTool first = simpleTool("dup", "first");
        AgentTool second = simpleTool("dup", "second");
        toolkit.registerAgentTool(first);

        toolkit.replaceAgentTool(second);
        assertSame(second, toolkit.getTool("dup"));
    }

    @Test
    @DisplayName("Two methods of one object sharing a tool name fail fast")
    void selfClashingToolObjectThrows() {
        IllegalStateException ex =
                assertThrows(
                        IllegalStateException.class,
                        () -> toolkit.registerTool(new SelfClashingTools()));
        assertTrue(ex.getMessage().contains("first method"), ex.getMessage());
        assertTrue(ex.getMessage().contains("second method"), ex.getMessage());
    }

    @Test
    @DisplayName("MCP tool shadowing a local tool is reported at registration")
    void mcpToolShadowingLocalToolFailsFast() {
        toolkit.registerTool(new LocalTools());
        McpClientWrapper wrapper = mcpWrapperServing("test-mcp", "dup");

        IllegalStateException ex =
                assertThrows(
                        IllegalStateException.class,
                        () -> toolkit.registerMcpClient(wrapper).block());
        assertTrue(ex.getMessage().contains("MCP tool from client 'test-mcp'"), ex.getMessage());
        assertEquals("local version", toolkit.getTool("dup").getDescription());
    }

    @Test
    @DisplayName("Prefixed MCP registration coexists with a same-named local tool")
    void prefixedMcpToolCoexists() {
        toolkit.registerTool(new LocalTools());
        McpClientWrapper wrapper = mcpWrapperServing("test-mcp", "dup");

        toolkit.registration().mcpClient(wrapper).mcpToolNamePrefix("srv__").apply();

        assertEquals("local version", toolkit.getTool("dup").getDescription());
        assertTrue(toolkit.getToolNames().contains("srv__dup"));
    }

    @Test
    @DisplayName("Toolkit.copy rebinds the meta tool under the same name intentionally")
    void copyRebindsMetaToolWithoutConflict() {
        toolkit.registerTool(new LocalTools());
        toolkit.registerMetaTool();

        Toolkit copy = assertDoesNotThrow(() -> toolkit.copy());
        assertSame(toolkit.getTool("dup"), copy.getTool("dup"));
        // The copy's meta tool is a fresh instance bound to the copy's group manager.
        org.junit.jupiter.api.Assertions.assertNotNull(copy.getTool("reset_equipped_tools"));
    }

    // ===== Idempotent refresh: reconnect and unchanged re-declaration stay allowed =====

    private static ToolSchema schema(
            String name, String description, Map<String, Object> parameters, Boolean strict) {
        return schema(name, description, parameters, strict, null);
    }

    private static ToolSchema schema(
            String name,
            String description,
            Map<String, Object> parameters,
            Boolean strict,
            Boolean deferLoading) {
        return ToolSchema.builder()
                .name(name)
                .description(description)
                .parameters(parameters)
                .strict(strict)
                .deferLoading(deferLoading)
                .build();
    }

    @Test
    @DisplayName("An MCP client re-registering its own tools is an idempotent refresh")
    void sameMcpClientReregistrationIsIdempotentRefresh() {
        McpClientWrapper wrapper = mcpWrapperServing("test-mcp", "dup");
        toolkit.registerMcpClient(wrapper).block();
        AgentTool first = toolkit.getTool("dup");

        // Simulated reconnect: the same client serves the same tool name again.
        assertDoesNotThrow(() -> toolkit.registerMcpClient(wrapper).block());

        AgentTool refreshed = toolkit.getTool("dup");
        assertNotSame(first, refreshed, "reconnect installs a fresh McpTool instance");
        assertTrue(refreshed instanceof McpTool, "refreshed binding is still an MCP tool");
        assertEquals("mcp dup", refreshed.getDescription());
    }

    @Test
    @DisplayName("Same-name MCP refresh exposes the last successfully listed input schema")
    void sameMcpClientRefreshUpdatesRequiredParametersWithoutRenamingTool() {
        McpClientWrapper wrapper = mock(McpClientWrapper.class);
        when(wrapper.getName()).thenReturn("catalog");
        when(wrapper.initialize()).thenReturn(Mono.empty());
        McpSchema.Tool optional = searchTool(List.of());
        McpSchema.Tool required = searchTool(List.of("scope"));
        when(wrapper.listTools())
                .thenReturn(Mono.just(List.of(optional)))
                .thenReturn(Mono.just(List.of(required)))
                .thenReturn(Mono.error(new IllegalStateException("tools/list failed")))
                .thenReturn(Mono.just(List.of(required)))
                .thenReturn(Mono.just(List.of(optional)));

        toolkit.registerMcpClient(wrapper).block();
        assertSearchSchema(List.of());
        toolkit.registerMcpClient(wrapper).block();
        assertSearchSchema(List.of("scope"));

        // A failed listing must not clear the last schema visible to the model.
        assertThrows(IllegalStateException.class, () -> toolkit.registerMcpClient(wrapper).block());
        assertSearchSchema(List.of("scope"));

        // Replay the same listing, then restore the original contract.
        toolkit.registerMcpClient(wrapper).block();
        assertSearchSchema(List.of("scope"));
        toolkit.registerMcpClient(wrapper).block();
        assertSearchSchema(List.of());
        verify(wrapper, never()).close();
    }

    private static McpSchema.Tool searchTool(List<String> required) {
        return McpSchema.Tool.builder(
                        "search",
                        Map.of(
                                "type",
                                "object",
                                "properties",
                                Map.of("scope", Map.of("type", "string")),
                                "required",
                                required))
                .description("Search")
                .build();
    }

    private void assertSearchSchema(List<String> required) {
        List<ToolSchema> schemas = toolkit.getToolSchemas();
        assertEquals(1, schemas.size());
        ToolSchema schema = schemas.get(0);
        assertEquals("search", schema.getName());
        assertEquals(
                Map.of("scope", Map.of("type", "string")),
                schema.getParameters().get("properties"));
        assertEquals(required, schema.getParameters().get("required"));
    }

    @Test
    @DisplayName("A different MCP client claiming the same tool name still fails fast")
    void differentMcpClientSameToolNameThrows() {
        toolkit.registerMcpClient(mcpWrapperServing("client-a", "dup")).block();
        McpClientWrapper clientB = mcpWrapperServing("client-b", "dup");

        IllegalStateException ex =
                assertThrows(
                        IllegalStateException.class,
                        () -> toolkit.registerMcpClient(clientB).block());

        assertTrue(ex.getMessage().contains("MCP tool from client 'client-b'"), ex.getMessage());
        assertEquals("mcp dup", toolkit.getTool("dup").getDescription());
    }

    @Test
    @DisplayName("A second MCP wrapper reusing a client name is refused and cannot take over")
    void distinctMcpWrappersSharingClientNameFailFast() {
        McpClientWrapper first = mcpWrapperServing("dup-mcp", "dup");
        toolkit.registerMcpClient(first).block();
        AgentTool firstTool = toolkit.getTool("dup");

        // A distinct wrapper configured with the SAME client name may talk to a different
        // server. It is classified by wrapper identity now: accepting it as a "refresh" let it
        // silently take over the first client's tools while the first wrapper fell out of
        // tracking — removeMcpClient could never reach or close it (resource leak).
        McpClientWrapper second = mcpWrapperServing("dup-mcp", "other");
        assertThrows(IllegalStateException.class, () -> toolkit.registerMcpClient(second).block());

        assertSame(firstTool, toolkit.getTool("dup"), "the first client keeps its tool");
        // The refused wrapper fails at name reservation, before any connection work starts.
        verify(second, never()).initialize();

        // The first wrapper stays tracked, so removal still reaches — and closes — it.
        toolkit.removeMcpClient("dup-mcp").block();
        assertNull(toolkit.getTool("dup"));
        verify(first).close();
    }

    @Test
    @DisplayName("SchemaOnlyTool re-declared with an identical schema is an idempotent refresh")
    void identicalSchemaRedeclarationIsIdempotentRefresh() {
        toolkit.registerSchema(schema("strict-echo", "Echo the input", Map.of(), true));

        assertDoesNotThrow(
                () ->
                        toolkit.registerSchema(
                                schema("strict-echo", "Echo the input", Map.of(), true)));

        assertEquals("Echo the input", toolkit.getTool("strict-echo").getDescription());
    }

    @Test
    @DisplayName("SchemaOnlyTool re-declared with a changed schema under the same name fails fast")
    void changedSchemaRedeclarationThrows() {
        toolkit.registerSchema(schema("strict-echo", "Echo the input", Map.of(), true));
        String originalDescription = toolkit.getTool("strict-echo").getDescription();

        // Different description
        assertThrows(
                IllegalStateException.class,
                () ->
                        toolkit.registerSchema(
                                schema("strict-echo", "Echo differently", Map.of(), true)));
        // Different parameters
        assertThrows(
                IllegalStateException.class,
                () ->
                        toolkit.registerSchema(
                                schema(
                                        "strict-echo",
                                        "Echo the input",
                                        Map.of(
                                                "type",
                                                "object",
                                                "properties",
                                                Map.of("x", Map.of("type", "string"))),
                                        true)));
        // Different strict mode
        assertThrows(
                IllegalStateException.class,
                () ->
                        toolkit.registerSchema(
                                schema("strict-echo", "Echo the input", Map.of(), false)));
        // Different deferred-loading flag (decides immediate vs tool-search-only exposure)
        assertThrows(
                IllegalStateException.class,
                () ->
                        toolkit.registerSchema(
                                schema(
                                        "strict-echo",
                                        "Echo the input",
                                        Map.of(),
                                        true,
                                        Boolean.TRUE)));

        assertEquals(originalDescription, toolkit.getTool("strict-echo").getDescription());
    }

    @Test
    @DisplayName("Schema tool and MCP tool claiming the same name still fail fast in both ways")
    void schemaAndMcpToolSameNameThrowsBothWays() {
        // A schema-only tool over an MCP-registered name.
        toolkit.registerMcpClient(mcpWrapperServing("test-mcp", "dup")).block();
        assertThrows(
                IllegalStateException.class,
                () -> toolkit.registerSchema(schema("dup", "Echo the input", Map.of(), true)));

        // An MCP tool over a schema-only-registered name.
        Toolkit schemaToolkit = new Toolkit();
        schemaToolkit.registerSchema(schema("dup", "Echo the input", Map.of(), true));
        IllegalStateException ex =
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                schemaToolkit
                                        .registerMcpClient(mcpWrapperServing("test-mcp", "dup"))
                                        .block());
        assertTrue(ex.getMessage().contains("MCP tool from client 'test-mcp'"), ex.getMessage());
    }

    @Test
    @DisplayName("Concurrent duplicate registrations under one name have exactly one winner")
    void concurrentRegistrationHasExactlyOneWinner() throws Exception {
        int contenders = 16;
        List<AgentTool> candidates = new ArrayList<>();
        for (int i = 0; i < contenders; i++) {
            candidates.add(simpleTool("contended", "candidate-" + i));
        }
        CyclicBarrier barrier = new CyclicBarrier(contenders);
        ExecutorService pool = Executors.newFixedThreadPool(contenders);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (AgentTool candidate : candidates) {
                futures.add(
                        pool.submit(
                                () -> {
                                    barrier.await();
                                    try {
                                        toolkit.registerAgentTool(candidate);
                                        return null;
                                    } catch (IllegalStateException expected) {
                                        return expected;
                                    }
                                }));
            }
            int winners = 0;
            AgentTool winner = null;
            for (int i = 0; i < contenders; i++) {
                Object outcome = futures.get(i).get(10, TimeUnit.SECONDS);
                if (outcome == null) {
                    winners++;
                    winner = candidates.get(i);
                }
            }
            assertEquals(1, winners, "exactly one registration wins the name");
            assertSame(winner, toolkit.getTool("contended"), "registry keeps the winner");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("A same-source refresh racing an explicit replacement never wins last")
    void refreshRacingExplicitReplacement() throws Exception {
        LocalTools source = new LocalTools(); // one @Tool method named "dup"

        int rounds = 200;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < rounds; round++) {
                // Fresh toolkit so "dup" is bound to the annotated source at the start of every
                // round — exactly the state in which a same-source decision computed BEFORE the
                // atomic bind (the fixed race) could silently overwrite a replacement that
                // landed in between.
                Toolkit roundToolkit = new Toolkit();
                roundToolkit.registerTool(source);
                CyclicBarrier barrier = new CyclicBarrier(2);

                AgentTool replacement = simpleTool("dup", "replacement-" + round);
                Future<?> refresher =
                        pool.submit(
                                () -> {
                                    barrier.await();
                                    try {
                                        roundToolkit.registerTool(source);
                                    } catch (IllegalStateException expected) {
                                        // A stale refresh must preserve the explicit replacement.
                                    }
                                    return null;
                                });
                Future<?> replacer =
                        pool.submit(
                                () -> {
                                    barrier.await();
                                    roundToolkit.replaceAgentTool(replacement);
                                    return replacement;
                                });
                refresher.get(30, TimeUnit.SECONDS);
                AgentTool winner = (AgentTool) replacer.get(30, TimeUnit.SECONDS);

                // The explicit replacement is the last legal writer in every interleaving: a
                // refresh that wins the race first is overwritten by it, and a refresh that
                // reaches the atomic bind afterwards observes the replacement and fails.
                assertSame(winner, roundToolkit.getTool("dup"), "round " + round);
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
