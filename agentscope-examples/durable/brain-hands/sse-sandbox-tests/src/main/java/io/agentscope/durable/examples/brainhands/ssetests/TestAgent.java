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
package io.agentscope.durable.examples.brainhands.ssetests;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.agentscope.AgentScopeAdapter;
import java.util.List;
import java.util.Map;
import reactor.core.publisher.Flux;

/** An offline agent runs the workspace tests once per turn and returns their output. */
final class TestAgent {
    private TestAgent() {}

    static AgentScopeAdapter adapter() {
        return AgentScopeAdapter.forReAct(
                binding ->
                        ReActAgent.builder()
                                .name("workspace-tests")
                                .model(offlineModel(binding.context().getTurnId()))
                                .stateStore(new InMemoryAgentStateStore())
                                .permissionContext(
                                        PermissionContextState.builder()
                                                .mode(PermissionMode.BYPASS)
                                                .build()),
                List.of(SandboxTests.RUN_TESTS));
    }

    private static Model offlineModel(String turnId) {
        String callId = "tests-" + turnId;
        return new Model() {
            @Override
            public String getModelName() {
                return "offline-workspace-tests";
            }

            @Override
            public Flux<ChatResponse> stream(
                    List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                var applied =
                        messages.stream()
                                .flatMap(
                                        message ->
                                                message
                                                        .getContentBlocks(ToolResultBlock.class)
                                                        .stream())
                                .filter(
                                        result ->
                                                callId.equals(result.getId())
                                                        && SandboxTests.RUN_TESTS
                                                                .name()
                                                                .equals(result.getName())
                                                        && !result.isSuspended())
                                .findFirst();
                if (applied.isEmpty())
                    return Flux.just(
                            ChatResponse.builder()
                                    .content(
                                            List.of(
                                                    ToolUseBlock.builder()
                                                            .id(callId)
                                                            .name(SandboxTests.RUN_TESTS.name())
                                                            .input(
                                                                    Map.of(
                                                                            "command",
                                                                            SandboxTests.COMMAND))
                                                            .build()))
                                    .build());
                if (applied.get().getState() != ToolResultState.SUCCESS)
                    return Flux.error(
                            new IllegalStateException(
                                    "Sandbox tests failed: " + applied.get().getOutput()));
                var result = (TextBlock) applied.get().getOutput().get(0);
                String output = DurableJson.parse(result.getText()).required("output").textValue();
                return Flux.just(
                        ChatResponse.builder()
                                .content(List.of(TextBlock.builder().text(output).build()))
                                .build());
            }
        };
    }
}
