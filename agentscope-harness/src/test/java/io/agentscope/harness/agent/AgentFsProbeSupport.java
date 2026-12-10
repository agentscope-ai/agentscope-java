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
package io.agentscope.harness.agent;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystemWithShell;
import io.agentscope.harness.agent.filesystem.model.ExecuteResponse;
import io.agentscope.harness.agent.tool.FilesystemTool;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import reactor.core.publisher.Flux;

/** Shared helpers for the file-tool probing tests. */
final class AgentFsProbeSupport {

    static final RuntimeContext RT = RuntimeContext.empty();

    private AgentFsProbeSupport() {}

    static HarnessAgent build(
            Path workspace, AbstractFilesystem primary, Map<String, AbstractFilesystem> routes) {
        HarnessAgent.Builder builder =
                HarnessAgent.builder()
                        .name("fs-probe")
                        .model(stubModel())
                        .workspace(workspace)
                        .abstractFilesystem(primary);
        routes.forEach(builder::filesystemRoute);
        return builder.build();
    }

    static FilesystemTool tool(HarnessAgent agent) {
        return new FilesystemTool(agent.workspaceFilesystem(), agent.pathNormalizer());
    }

    static String text(ToolResultBlock result) {
        return result.getOutput().stream()
                .filter(b -> b instanceof TextBlock)
                .map(b -> ((TextBlock) b).getText())
                .collect(Collectors.joining());
    }

    static ExecuteResponse shell(LocalFilesystemWithShell fs, String command) {
        return fs.execute(RT, command, 30);
    }

    static String shellOutput(LocalFilesystemWithShell fs, String command) {
        return shell(fs, command).output();
    }

    private static Model stubModel() {
        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("probe-model");
        when(model.stream(anyList(), any(), any()))
                .thenReturn(
                        Flux.just(
                                new ChatResponse(
                                        "probe-id",
                                        List.of(TextBlock.builder().text("ok").build()),
                                        null,
                                        Map.of(),
                                        "stop")));
        return model;
    }
}
