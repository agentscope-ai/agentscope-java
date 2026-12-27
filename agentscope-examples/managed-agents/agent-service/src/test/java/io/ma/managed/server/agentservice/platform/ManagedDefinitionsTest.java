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
package io.ma.managed.server.agentservice.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.store.RecordStore;
import io.agentscope.extensions.durable.mcp.McpConnections;
import io.agentscope.extensions.durable.mcp.McpExecutor;
import io.ma.managed.server.durable.ManagedMcpClients;
import io.ma.managed.server.durable.ManagedProfile;
import io.modelcontextprotocol.spec.McpSchema;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class ManagedDefinitionsTest {
    private ManagedDefinitions definitions() {
        return new ManagedDefinitions(
                DurableJson.parse(
                        """
                        {"model":{"provider":"openai","api":"openai-completions","id":"model","credentialEnv":"MANAGED_MODEL_KEY"}}
                        """),
                mock(ManagedMcpClients.class));
    }

    private ObjectNode resolved() {
        return (ObjectNode)
                DurableJson.parse(
                        """
                        {"agentSnapshot":{"name":"agent","model":"model"},"session":{"ownerId":"owner"},"environment":{"id":"environment","type":"local"}}
                        """);
    }

    @Test
    void workspaceFilesRequireAnExplicitGrantAndAlwaysExecuteInTheHarness() {
        var definitions = definitions();
        var input = resolved();
        var existing = definitions.freeze("tenant", "namespace", "id", input);
        assertFalse(existing.tools().containsKey("workspace_read_file"));
        assertFalse(existing.tools().containsKey("workspace_write_file"));
        assertEquals("hands", existing.tool("write_file").route());

        input.withObject("/agentSnapshot")
                .set(
                        "tools",
                        DurableJson.parse(
                                """
                                [{"type":"agent_toolset","configs":[
                                 {"name":"workspace_read_file","enabled":true,
                                  "permissionPolicy":{"type":"always_ask"}},
                                 {"name":"workspace_write_file","enabled":false}]}]
                                """));
        var enabled = definitions.freeze("tenant", "namespace", "id", input);
        assertEquals(
                ManagedProfile.Permission.ASK, enabled.tool("workspace_read_file").permission());
        assertEquals("native", enabled.tool("workspace_read_file").route());
        assertFalse(enabled.tools().containsKey("workspace_write_file"));
        assertFalse(
                enabled.bindings().stream().anyMatch(b -> b.name().equals("workspace_read_file")));
        assertThrows(
                SecurityException.class, () -> enabled.binding("workspace_read_file", "hands"));

        input.set("toolNames", DurableJson.value(List.of("read_file")));
        var restricted = definitions.freeze("tenant", "namespace", "child", input);
        assertFalse(restricted.tools().containsKey("workspace_read_file"));
        input.set("toolNames", DurableJson.value(List.of("workspace_write_file")));
        assertThrows(
                IllegalArgumentException.class,
                () -> definitions.freeze("tenant", "namespace", "child", input));
    }

    @Test
    void workspaceRequiresBooleanOptInAndExplicitChildToolNames() {
        var input = resolved();
        var snapshot = input.withObject("/agentSnapshot");
        snapshot.set(
                "tools",
                DurableJson.parse(
                        """
                              [{"type":"agent_toolset","configs":[{"name":"workspace_read_file"},
                                {"name":"workspace_write_file","enabled":"true"},
                        {"name":"workspace_read_file","enabled":false}]}]
                        """));
        var definitions = definitions();
        var profile = definitions.freeze("tenant", "namespace", "id", input);
        assertFalse(profile.tools().containsKey("workspace_read_file"));
        assertFalse(profile.tools().containsKey("workspace_write_file"));

        snapshot.set(
                "tools",
                DurableJson.parse(
                        """
                        [{"type":"agent_toolset","configs":[{"name":"workspace_read_file","enabled":true}]}]
                        """));
        var child = input.deepCopy();
        input.withObject("/childAgents").set("reader", child);
        var inherited = definitions.freeze("tenant", "namespace", "id", input);
        var template =
                DurableJson.convert(inherited.tool("agent__reader").target(), ManagedProfile.class);
        assertFalse(template.tools().containsKey("workspace_read_file"));
        child.putArray("toolNames").add("workspace_read_file");
        var granted = definitions.freeze("tenant", "namespace", "id", input);
        template =
                DurableJson.convert(granted.tool("agent__reader").target(), ManagedProfile.class);
        assertEquals(ManagedProfile.Kind.WORKSPACE, template.tool("workspace_read_file").kind());
    }

    @Test
    void blankModelUsesOnlyTheConfiguredDefaultAlias() {
        var input = resolved();
        input.withObject("/agentSnapshot").put("model", "");
        assertThrows(
                IllegalArgumentException.class,
                () -> definitions().freeze("tenant", "namespace", "id", input));
        var definitions =
                new ManagedDefinitions(
                        DurableJson.parse(
                                """
                                {"default":{"provider":"openai","api":"openai-completions","id":"fixture","credentialEnv":"MANAGED_MODEL_KEY"}}
                                """),
                        mock(ManagedMcpClients.class));
        assertEquals(
                "fixture",
                definitions.freeze("tenant", "namespace", "id", input).model().path("id").asText());
    }

    @Test
    void deviceCapabilitiesBelongToOneApprovedDevice() {
        var input = resolved();
        input.put("personalDeviceId", "laptop");
        input.putArray("personalDeviceCapabilities")
                .add("device_search")
                .add("device_write_file")
                .add("ignore");
        var profile = definitions().freeze("tenant", "namespace", "id", input);
        assertEquals(ManagedProfile.Kind.DEVICE, profile.tool("device_search").kind());
        assertEquals(
                "laptop", profile.tool("device_write_file").target().path("deviceId").asText());
        assertEquals(ManagedProfile.Permission.ASK, profile.tool("device_write_file").permission());
        assertFalse(profile.tools().containsKey("device_execute"));
        assertFalse(profile.tools().containsKey("ignore"));
    }

    @Test
    void rebindingSpecialistsPreservesBackgroundJobControls() {
        var definitions = definitions();
        var input = resolved();
        input.withObject("/childAgents").set("research", resolved());
        var profile = definitions.freeze("tenant", "namespace", "id", input);
        var revisions = new ManagedRevisions(mock(RecordStore.class), null, definitions, null);
        var rebound =
                revisions.bindModels(
                        profile, definitions.models.snapshot(), DurableJson.value("model"));
        assertEquals(profile.tool("start_job"), rebound.tool("start_job"));
        assertEquals(profile.tool("list_jobs"), rebound.tool("list_jobs"));
        assertEquals(profile.tool("agent__research"), rebound.tool("agent__research"));
    }

    @Test
    void admittedSandboxBindingsIncludeTheExecutorTargetKind() {
        var profile = definitions().freeze("tenant", "namespace", "id", resolved());
        Map.of("execute", "sandbox.exec", "read_file", "fs.download", "write_file", "fs.upload")
                .forEach(
                        (name, operation) ->
                                assertEquals(
                                        DurableJson.value(
                                                Map.of("kind", "sandbox", "operation", operation)),
                                        profile.binding(name, "hands").target()));
    }

    @Test
    void discoveryFreezesRecoveryDescriptorsAndHidesControlTools() {
        var client = mock(McpClientWrapper.class);
        var tool =
                DurableJson.convert(
                        DurableJson.parse(
                                """
                                {"name":"work","description":"work","inputSchema":{"type":"object"},
                                 "_meta":{"io.agentscope.durable/execution":{"version":1,"queryTool":"query","cancelTool":"cancel","idempotentStart":false}}}
                                """),
                        McpSchema.Tool.class);
        var query =
                DurableJson.convert(
                        DurableJson.parse(
                                """
                                {"name":"query","inputSchema":{"type":"object"},"annotations":{"readOnlyHint":true}}
                                """),
                        McpSchema.Tool.class);
        var cancel =
                DurableJson.convert(
                        DurableJson.parse(
                                """
                                {"name":"cancel","inputSchema":{"type":"object"}}
                                """),
                        McpSchema.Tool.class);
        when(client.listTools()).thenReturn(Mono.just(List.of(tool, query, cancel)));
        try (var pool = new McpConnections(2, Duration.ofMinutes(1), config -> client);
                var clients = new ManagedMcpClients(pool)) {
            var definitions =
                    new ManagedDefinitions(
                            DurableJson.parse(
                                    """
                                    {"model":{"provider":"openai","api":"openai-completions","id":"model","credentialEnv":"MANAGED_MODEL_KEY"}}
                                    """),
                            clients);
            var input = resolved();
            input.withObject("/agentSnapshot")
                    .set(
                            "mcpServers",
                            DurableJson.value(
                                    List.of(
                                            Map.of(
                                                    "name",
                                                    "remote",
                                                    "url",
                                                    "https://fixture.example/mcp"))));
            input.withObject("/agentSnapshot")
                    .set(
                            "tools",
                            DurableJson.parse(
                                    """
                                    [{"type":"mcp_toolset","mcpServerName":"remote","defaultConfig":{"enabled":true,"permissionPolicy":{"type":"always_allow"}}}]
                                    """));
            var profile = definitions.freeze("tenant", "namespace", "id", input);
            assertFalse(profile.tools().containsKey("remote__query"));
            assertFalse(profile.tools().containsKey("remote__cancel"));
            var frozen = profile.tools().get("remote__work");
            assertNotNull(frozen);
            assertEquals(ManagedProfile.Permission.ALLOW, frozen.permission());
            assertEquals(DurableJson.value(tool), frozen.target().get("descriptor"));
            assertEquals(
                    DurableJson.value(query), frozen.target().path("recoveryTools").get("query"));
            assertEquals(0, pool.status().borrowed());
            var executor =
                    new McpExecutor(
                            profile.binding("remote__work", "platform"),
                            invocation -> {
                                throw new AssertionError("No execution during discovery");
                            },
                            Duration.ofSeconds(1));
            assertEquals(true, executor.capabilities().lookupByExecutionId());
            assertEquals(true, executor.capabilities().cancellation());
        }
    }

    @Test
    void discoveredBindingsRespectTheMcpToolsetSelection() {
        var client = mock(McpClientWrapper.class);
        var catalog =
                List.of("search", "lookup", "export").stream()
                        .map(
                                name ->
                                        DurableJson.convert(
                                                DurableJson.value(
                                                        Map.of(
                                                                "name",
                                                                name,
                                                                "inputSchema",
                                                                Map.of("type", "object"))),
                                                McpSchema.Tool.class))
                        .toList();
        when(client.listTools()).thenReturn(Mono.just(catalog));
        try (var pool = new McpConnections(2, Duration.ofMinutes(1), config -> client);
                var clients = new ManagedMcpClients(pool)) {
            var definitions = new ManagedDefinitions(definitions().models, clients);
            var input = resolved();
            var snapshot = input.withObject("/agentSnapshot");
            snapshot.set(
                    "mcpServers",
                    DurableJson.parse(
                            """
                            [{"name":"remote","url":"https://fixture.example/mcp","enableTools":["search","lookup"]}]
                            """));
            snapshot.set(
                    "tools",
                    DurableJson.parse(
                            """
                            [{"type":"mcp_toolset","mcpServerName":"remote","defaultConfig":{"enabled":false},
                              "configs":[{"name":"search","enabled":true},{"name":"export","enabled":true}]}]
                            """));
            var bindings = definitions.freeze("tenant", "namespace", "id", input).bindings();
            assertEquals(
                    List.of("remote__search"),
                    bindings.stream()
                            .map(b -> b.name())
                            .filter(n -> n.startsWith("remote__"))
                            .toList());
        }
    }

    @Test
    void resourcesAndMemoryTargetsAreFrozenAndCannotEscapeTheWorkspace() {
        var input = resolved();
        input.set(
                "memoryMounts",
                DurableJson.value(List.of(Map.of("storeId", "notes", "name", "Notes"))));
        input.withObject("/session")
                .set(
                        "resources",
                        DurableJson.value(
                                List.of(
                                        Map.of(
                                                "type",
                                                "file",
                                                "filename",
                                                "brief.txt",
                                                "content",
                                                "frozen"))));
        var frozen = definitions().freeze("tenant", "namespace", "id", input);
        assertEquals(
                "frozen",
                frozen.resolved().path("definitionFiles").path("resources/brief.txt").asText());
        assertEquals(ManagedProfile.Kind.MEMORY, frozen.tool("memory").kind());
        assertEquals(
                "notes",
                frozen.tool("memory").target().path("mounts").get(0).path("storeId").asText());
        input.withObject("/session")
                .set(
                        "resources",
                        DurableJson.value(
                                List.of(
                                        Map.of(
                                                "type",
                                                "file",
                                                "filename",
                                                "../escape",
                                                "content",
                                                "bad"))));
        assertThrows(
                IllegalArgumentException.class,
                () -> definitions().freeze("tenant", "namespace", "id", input));
    }

    @Test
    void unsupportedWiringIsRejectedBeforeAProfileCanBeAdmitted() {
        var input = resolved();
        input.withObject("/agentSnapshot").set("jev", DurableJson.value(Map.of("enabled", true)));
        assertThrows(
                IllegalArgumentException.class,
                () -> definitions().freeze("tenant", "namespace", "id", input));
        input.withObject("/agentSnapshot").remove("jev");
        input.withObject("/environment").put("type", "self_hosted");
        assertThrows(
                IllegalArgumentException.class,
                () -> definitions().freeze("tenant", "namespace", "id", input));
    }
}
