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
package io.agentscope.examples.documentation2.middleware;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.diagnostics.PromptCacheDiagnostics;
import io.agentscope.core.message.UserMessage;
import io.agentscope.extensions.model.dashscope.DashScopeChatModel;
import io.agentscope.extensions.model.dashscope.formatter.DashScopeChatFormatter;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Demonstrates opt-in prompt-cache diagnostics across two calls in the same thread.
 *
 * <p>Run with:
 *
 * <pre>
 *   export DASHSCOPE_API_KEY=your_key
 *   mvn exec:java -pl agentscope-examples/documentation \
 *       -Dexec.mainClass=io.agentscope.examples.documentation2.middleware.PromptCacheDiagnosticsExample
 * </pre>
 */
public final class PromptCacheDiagnosticsExample {

    private PromptCacheDiagnosticsExample() {}

    public static void main(String[] args) throws Exception {
        CountDownLatch reports = new CountDownLatch(2);
        PromptCacheDiagnostics diagnostics =
                PromptCacheDiagnostics.builder()
                        .noiseFloorTokens(1024)
                        .ttl(Duration.ofMinutes(5))
                        .listener(
                                diagnostic -> {
                                    System.out.println(diagnostic.format());
                                    reports.countDown();
                                })
                        .build();

        RuntimeContext context =
                RuntimeContext.builder()
                        .userId("demo-user")
                        .sessionId("prompt-cache-demo")
                        .threadId("main")
                        .build();

        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("cache-diagnostics-assistant")
                        .sysPrompt("Answer concisely.")
                        .model(
                                DashScopeChatModel.builder()
                                        .apiKey(System.getenv("DASHSCOPE_API_KEY"))
                                        .modelName("qwen-plus")
                                        .stream(true)
                                        .formatter(new DashScopeChatFormatter())
                                        .build())
                        .middleware(diagnostics)
                        .build()) {
            agent.call(List.of(new UserMessage("Introduce prompt caching briefly.")), context)
                    .block();
            agent.call(
                            List.of(
                                    new UserMessage(
                                            "Now describe one common reason a cache miss occurs.")),
                            context)
                    .block();
            if (!reports.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for prompt-cache diagnostics");
            }
        }
    }
}
