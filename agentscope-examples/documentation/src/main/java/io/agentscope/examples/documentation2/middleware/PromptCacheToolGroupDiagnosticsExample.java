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
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.Toolkit;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import reactor.core.publisher.Flux;

/**
 * Demonstrates how a tool-group activation appears in prompt-cache diagnostics.
 *
 * <p>This example is deterministic and requires no credentials. Its local model reports cache
 * usage for two calls in the same session. Between calls, the example activates a second tool
 * group, so the second diagnostic shows both the added tool schema and the active-group count
 * change.
 */
public final class PromptCacheToolGroupDiagnosticsExample {

    private PromptCacheToolGroupDiagnosticsExample() {}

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

        Toolkit toolkit = new Toolkit();
        toolkit.createToolGroup(
                "core_tools", "Tools available for every customer-support turn", true);
        toolkit.createToolGroup(
                "reporting_tools", "Tools enabled only when a report is requested", false);
        toolkit.registration().tool(new CustomerTools()).group("core_tools").apply();
        toolkit.registration().tool(new ReportingTools()).group("reporting_tools").apply();

        RuntimeContext context =
                RuntimeContext.builder()
                        .userId("demo-user")
                        .sessionId("prompt-cache-tools")
                        .threadId("main")
                        .build();

        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("tool-cache-diagnostics-assistant")
                        .model(new ScriptedCacheUsageModel())
                        .toolkit(toolkit)
                        .middleware(diagnostics)
                        .build()) {
            System.out.println("First call: core_tools is active.");
            agent.call(List.of(new UserMessage("Check customer C-100.")), context).block();

            System.out.println(
                    "Activating reporting_tools for the second call in the same session.");
            agent.updateAgentState(
                    context,
                    "enable reporting tools",
                    state ->
                            state.getToolContext()
                                    .setActivatedGroups(List.of("core_tools", "reporting_tools")));

            agent.call(
                            List.of(new UserMessage("Now export the customer report as a PDF.")),
                            context)
                    .block();
            if (!reports.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for prompt-cache diagnostics");
            }
        }
    }

    /** Tools available in the baseline turn. */
    public static final class CustomerTools {

        @Tool(name = "lookup_customer", description = "Look up a customer by customer ID")
        public String lookupCustomer(
                @ToolParam(name = "customerId", description = "Customer identifier")
                        String customerId) {
            return "Customer " + customerId;
        }
    }

    /** Tools added when the reporting group is activated. */
    public static final class ReportingTools {

        @Tool(name = "export_report", description = "Export a report in the requested format")
        public String exportReport(
                @ToolParam(name = "format", description = "Output format, for example PDF")
                        String format) {
            return "Report exported as " + format;
        }
    }

    /** Deterministic model that exposes the tools it receives and reports scripted cache usage. */
    private static final class ScriptedCacheUsageModel implements Model {

        private final AtomicInteger calls = new AtomicInteger();

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            int call = calls.incrementAndGet();
            System.out.println(
                    "[model] call "
                            + call
                            + " received tools: "
                            + tools.stream().map(ToolSchema::getName).toList());

            ChatUsage usage =
                    call == 1
                            ? new ChatUsage(2048, 20, 1500, 0, 0, 0, 0.1)
                            : new ChatUsage(2300, 20, 0, 2300, 0, 0, 0.1);
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text("Done.").build()))
                            .usage(usage)
                            .build());
        }

        @Override
        public String getModelName() {
            return "scripted-tool-cache-model";
        }
    }
}
