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
package io.agentscope.durable.examples.brainhands.echo;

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
import io.agentscope.core.tool.Toolkit;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.EventStreamOptions;
import io.agentscope.durable.Executor;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.SessionStreamEvent;
import io.agentscope.durable.agentscope.AgentScopeAdapter;
import java.util.List;
import java.util.Map;
import reactor.core.publisher.Flux;

/** Deterministic echo harness shared by the Durable integration probes. */
final class EchoHarness {
    static final String HARNESS = "echo-demo";
    static final String FINAL_ANSWER = "Hands result applied";

    static DurableRuntime runtime(SessionBackend backend, Executor executor) {
        var adapter =
                AgentScopeAdapter.forReAct(
                        binding -> {
                            var toolkit = new Toolkit();
                            toolkit.registerSchema(
                                    ToolSchema.builder()
                                            .name("echo")
                                            .description("Remote echo")
                                            .parameters(
                                                    Map.of(
                                                            "type",
                                                            "object",
                                                            "properties",
                                                            Map.of()))
                                            .build());
                            return ReActAgent.builder()
                                    .name(HARNESS)
                                    .model(offlineModel(binding.context().getTurnId()))
                                    .stateStore(new InMemoryAgentStateStore())
                                    .toolkit(toolkit)
                                    .permissionContext(
                                            PermissionContextState.builder()
                                                    .mode(PermissionMode.BYPASS)
                                                    .build());
                        },
                        Map.of("echo", "hands"));
        return DurableRuntime.builder()
                .backend(backend)
                .harness(HARNESS, "v1", adapter)
                .executor("hands", executor)
                .build();
    }

    static Model offlineModel(String turnId) {
        String callId = "echo-" + turnId;
        return new Model() {
            @Override
            public String getModelName() {
                return "offline-echo-demo";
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
                                                        && "echo".equals(result.getName())
                                                        && !result.isSuspended())
                                .findFirst();
                if (applied.isEmpty())
                    return Flux.just(
                            ChatResponse.builder()
                                    .content(
                                            List.of(
                                                    ToolUseBlock.builder()
                                                            .id(callId)
                                                            .name("echo")
                                                            .input(Map.of())
                                                            .build()))
                                    .build());
                if (applied.get().getState() != ToolResultState.SUCCESS)
                    return Flux.error(
                            new IllegalStateException("Echo Hands did not return success"));
                return Flux.just(
                        ChatResponse.builder()
                                .content(List.of(TextBlock.builder().text(FINAL_ANSWER).build()))
                                .build());
            }
        };
    }
}
