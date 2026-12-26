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
package io.agentscope.core.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * #2652: the {@code onSystemPrompt} middleware chain runs on shared pool threads whose TCCL was
 * captured once at pool-thread creation, so TCCL-dependent middleware (FreeMarker templates,
 * ServiceLoader SPI) fails in fat-jar deployments after the first call. Each middleware
 * invocation now runs with the loader captured from the thread that built the agent, on
 * whichever pool thread executes it.
 */
class OnSystemPromptTcclTest {

    @Test
    void onSystemPromptRunsWithTheBuilderThreadClassLoader() throws Exception {
        // A distinct loader instance: identity-comparable even though it delegates to the same
        // parent, so the assertion tells the agent's loader apart from the test's default one.
        URLClassLoader agentLoader = new URLClassLoader(new URL[0], getClass().getClassLoader());
        AtomicInteger invocations = new AtomicInteger();
        AtomicReference<ClassLoader> seen = new AtomicReference<>();
        AtomicReference<ClassLoader> firstMismatch = new AtomicReference<>();

        MiddlewareBase tcclProbe =
                new MiddlewareBase() {
                    @Override
                    public Mono<String> onSystemPrompt(
                            Agent agent, RuntimeContext ctx, String currentPrompt) {
                        invocations.incrementAndGet();
                        ClassLoader tccl = Thread.currentThread().getContextClassLoader();
                        seen.compareAndSet(null, tccl);
                        if (tccl != agentLoader && firstMismatch.get() == null) {
                            firstMismatch.set(tccl);
                        }
                        return Mono.just(currentPrompt);
                    }
                };

        // Build ON a thread carrying the custom loader: the agent captures that loader for the
        // middleware chain (the agent records it, it does not inherit threading from here).
        AtomicReference<ReActAgent> built = new AtomicReference<>();
        AtomicReference<Throwable> buildFailure = new AtomicReference<>();
        // Build ON the custom-loader thread: the agent captures that loader for the middleware
        // chain. The stream is subscribed OUTSIDE this scope, so the pre-fix code cannot pass
        // by inheriting the builder thread's TCCL.
        Thread builderThread =
                new Thread(
                        () -> {
                            try {
                                ChatModelBase model =
                                        new ChatModelBase() {
                                            @Override
                                            public String getModelName() {
                                                return "tccl-probe";
                                            }

                                            @Override
                                            protected Flux<ChatResponse> doStream(
                                                    List<Msg> messages,
                                                    List<ToolSchema> tools,
                                                    GenerateOptions options) {
                                                return Flux.just(
                                                        ChatResponse.builder()
                                                                .content(
                                                                        List.of(
                                                                                TextBlock.builder()
                                                                                        .text("ok")
                                                                                        .build()))
                                                                .build());
                                            }
                                        };
                                built.set(
                                        ReActAgent.builder()
                                                .name("asst")
                                                .model(model)
                                                .middleware(tcclProbe)
                                                .build());
                            } catch (Throwable t) {
                                buildFailure.set(t);
                            }
                        },
                        "builder");
        builderThread.setContextClassLoader(agentLoader);
        builderThread.start();
        builderThread.join(30_000);
        assertFalse(builderThread.isAlive(), "the agent must finish building");
        assertNull(buildFailure.get(), "building the agent must not fail");

        ReActAgent agent = built.get();
        List<AgentEvent> events =
                agent.streamEvents(
                                List.of(Msg.builder().role(MsgRole.USER).textContent("go").build()))
                        .collectList()
                        .block();
        assertNotNull(events);

        assertTrue(invocations.get() >= 1, "the middleware must be invoked");
        assertEquals(
                agentLoader,
                seen.get(),
                "onSystemPrompt must run with the loader the agent was built with");
        assertNull(firstMismatch.get(), "every invocation must see the agent's loader");
    }

    private static void assertFalse(boolean condition, String message) {
        if (condition) {
            throw new AssertionError(message);
        }
    }
}
