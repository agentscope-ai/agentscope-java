/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.ma.managed.server.web.catalog.spec;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.harness.agent.tools.ToolFilter;
import io.ma.managed.server.web.catalog.spec.AgentSpecTypes.AgentToolset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AgentSpecCodecTest {
    private final List<AgentToolset> groups =
            AgentSpecCodec.readTools(
                    """
                    [{"type":"agent_toolset","defaultConfig":{"enabled":false},"configs":[
                      {"name":"workspace_write_file","enabled":true},{"name":"bash","enabled":true}]},
                     {"type":"agent_toolset","mcpServerName":"second","configs":[
                      {"name":"workspace_read_file","enabled":true},{"name":"execute","enabled":false}]}]
                    """);

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void mixedDefaultsKeepNamedGrantsAndDenyWins(boolean reversed) {
        var config =
                AgentSpecCodec.managedToolsConfig(
                        reversed ? List.of(groups.get(1), groups.get(0)) : groups, null);
        assertFalse(config.isDefaultToolsEnabled());
        assertTrue(ToolFilter.isAllowed("workspace_write_file", config));
        assertTrue(ToolFilter.isAllowed("workspace_read_file", config));
        assertFalse(ToolFilter.isAllowed("execute", config));
        assertFalse(ToolFilter.isAllowed("list_files", config));
    }

    @Test
    void singleGroupKeepsItsOwnDefaultForUnlistedTools() {
        var off = AgentSpecCodec.managedToolsConfig(List.of(groups.get(0)), null);
        assertTrue(ToolFilter.isAllowed("workspace_write_file", off));
        assertFalse(ToolFilter.isAllowed("list_files", off));
        var on = AgentSpecCodec.managedToolsConfig(List.of(groups.get(1)), null);
        assertTrue(ToolFilter.isAllowed("list_files", on));
        assertFalse(ToolFilter.isAllowed("execute", on));
    }
}
