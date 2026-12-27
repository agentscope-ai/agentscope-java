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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableJson;
import io.ma.managed.server.durable.ManagedMcpClients;
import io.ma.managed.server.durable.ManagedProfile;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class ManagedChildFileGrantTest {
    @Test
    void publishedGrantCasesMatchTheJavaLoader() throws Exception {
        var definitions =
                new ManagedDefinitions(
                        DurableJson.parse(
                                """
                                {"model":{"provider":"openai","api":"openai-completions","id":"model","credentialEnv":"MANAGED_MODEL_KEY"}}
                                """),
                        mock(ManagedMcpClients.class));
        try (var input =
                getClass().getResourceAsStream("/managed-profile/child-file-grants.json")) {
            for (var row :
                    DurableJson.parse(new String(input.readAllBytes(), StandardCharsets.UTF_8))) {
                var root =
                        (ObjectNode)
                                DurableJson.parse(
                                        """
                                        {"agentSnapshot":{"name":"parent","model":"model"},"session":{"ownerId":"owner"},"environment":{"type":"local"}}
                                        """);
                root.withObject("/agentSnapshot").set("tools", row.required("tools"));
                var child = root.deepCopy();
                if (row.has("grants")) child.set("toolNames", row.required("grants"));
                root.withObject("/childAgents").set("review", child);
                String label = row.required("name").asText();
                if (row.has("error")) {
                    var error =
                            assertThrows(
                                    IllegalArgumentException.class,
                                    () -> definitions.freeze("tenant", "ns", "id", root),
                                    label);
                    assertEquals("Child requested an unavailable tool", error.getMessage(), label);
                } else {
                    var profile = definitions.freeze("tenant", "ns", "id", root);
                    var template =
                            DurableJson.convert(
                                    profile.tool("agent__review").target(), ManagedProfile.class);
                    var tool = template.tools().get("workspace_read_file");
                    assertEquals(
                            row.path("permission").asText(null),
                            tool == null ? null : tool.permission().name(),
                            label);
                }
            }
        }
    }
}
