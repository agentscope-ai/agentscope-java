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
package io.agentscope.examples.documentation2.harness.subagent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolErrorKind;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SubagentToolExampleTest {

    @Test
    void onlyTheSpawnedAgentCanLookUpTheOrder(@TempDir Path workspace) {
        try (HarnessAgent parent = SubagentToolExample.orchestrator(workspace)) {
            Toolkit tools = parent.getToolkit();
            assertTrue(
                    tools.getToolSchemas().stream()
                            .noneMatch(schema -> schema.getName().equals("lookup_order")));

            ToolUseBlock direct =
                    ToolUseBlock.builder()
                            .id("direct")
                            .name("lookup_order")
                            .input(Map.of())
                            .content("{}")
                            .build();
            ToolResultBlock denied =
                    tools.callTool(ToolCallParam.builder().toolUseBlock(direct).build())
                            .block(Duration.ofSeconds(5));
            assertEquals(
                    ToolErrorKind.NOT_FOUND.getValue(),
                    denied.getMetadata().get(ToolResultBlock.METADATA_ERROR_KIND));

            Msg reply =
                    parent.call(new UserMessage("Where is my order?"))
                            .block(Duration.ofSeconds(30));
            assertTrue(
                    reply.getTextContent().contains("Order 42 has shipped."),
                    reply::getTextContent);
        }
    }
}
