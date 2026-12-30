/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.core.middleware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.test.MockModel;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class MiddlewareToolsTest {
    static class Tools {
        @Tool(name = "middleware_ping", description = "ping")
        public String ping() {
            return "pong";
        }
    }

    @Test
    void middlewareToolsAreRegisteredOnTheAgentCopyEvenWithoutActiveHooks() {
        MiddlewareBase middleware =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return Set.of();
                    }

                    @Override
                    public List<Object> providedTools() {
                        return List.of(new Tools());
                    }
                };
        Toolkit original = new Toolkit();
        ReActAgent agent =
                ReActAgent.builder()
                        .name("a")
                        .model(new MockModel("ok"))
                        .toolkit(original)
                        .middleware(middleware)
                        .build();
        assertNotNull(agent.getToolkit().getTool("middleware_ping"));
        assertNotNull(agent.getToolkit().copy().getTool("middleware_ping"));
        assertNull(original.getTool("middleware_ping"));
        assertFalse(
                agent.middlewaresAt(MiddlewareBase.ExtensionPoint.ON_ACTING).contains(middleware));
        var call =
                ToolUseBlock.builder().id("call").name("middleware_ping").input(Map.of()).build();
        var result =
                agent.getToolkit()
                        .callTool(ToolCallParam.builder().toolUseBlock(call).build())
                        .block();
        assertEquals("\"pong\"", ((TextBlock) result.getOutput().get(0)).getText());
    }

    @Test
    void defaultToolProvisionIsEmpty() {
        assertTrue(new MiddlewareBase() {}.providedTools().isEmpty());
    }

    @Test
    @SuppressWarnings("deprecation")
    void aLegacyHookCanAlsoImplementMiddlewareWithoutOverridingEitherToolMethod() {
        class Both implements Hook, MiddlewareBase {
            @Override
            public <T extends HookEvent> Mono<T> onEvent(T event) {
                return Mono.just(event);
            }
        }
        Both both = new Both();
        assertTrue(both.tools().isEmpty());
        assertTrue(both.providedTools().isEmpty());
    }

    @Test
    @SuppressWarnings("deprecation")
    void sameObjectRegisteredAsLegacyHookAndMiddlewareDoesNotDuplicateTools() {
        class Both implements Hook, MiddlewareBase {
            @Override
            public List<Object> tools() {
                return List.of(new Tools());
            }

            @Override
            public <T extends HookEvent> Mono<T> onEvent(T event) {
                return Mono.just(event);
            }
        }
        Both both = new Both();
        ReActAgent agent =
                ReActAgent.builder()
                        .name("a")
                        .model(new MockModel("ok"))
                        .hook(both)
                        .middleware(both)
                        .build();
        assertNotNull(agent.getToolkit().getTool("middleware_ping"));
    }
}
