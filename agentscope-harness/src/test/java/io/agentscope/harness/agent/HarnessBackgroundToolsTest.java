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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionDecision;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.ToolkitConfig;
import io.agentscope.harness.agent.bus.MessageBus;
import io.agentscope.harness.agent.bus.WorkspaceMessageBus;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

class HarnessBackgroundToolsTest {
    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(10);
    private final String session = java.util.UUID.randomUUID().toString();
    @TempDir Path workspace;

    @ParameterizedTest
    @CsvSource({"true,true,true", "true,false,false", "false,true,false"})
    void acceptedCallFinishesIndependentlyAndResultsReachNextReasoning(
            boolean hostAllows, boolean requestWake, boolean expectedWake) {
        var actualResult = Sinks.<ToolResultBlock>one();
        var calls = new AtomicInteger();
        var foregroundCalls = new AtomicInteger();
        var toolkit = new Toolkit();
        toolkit.registerAgentTool(
                tool(
                        "work",
                        true,
                        param -> {
                            assertEquals(Map.of("value", "a"), param.getInput());
                            calls.incrementAndGet();
                            return actualResult.asMono();
                        }));
        toolkit.registerAgentTool(
                tool(
                        "foreground",
                        true,
                        param -> {
                            foregroundCalls.incrementAndGet();
                            return Mono.just(ToolResultBlock.success("foreground finished"));
                        }));
        var model =
                new ScriptedModel(
                        List.of(
                                use(
                                        "bg",
                                        "work",
                                        Map.of(
                                                "value",
                                                "a",
                                                "background",
                                                true,
                                                "wake_on_completion",
                                                requestWake)),
                                use("fg", "foreground", Map.of("value", "b"))));
        var bus = bus();
        try (var agent =
                HarnessAgent.builder()
                        .name("background-test")
                        .model(model)
                        .workspace(workspace)
                        .toolkit(toolkit)
                        .messageBus(bus)
                        .backgroundTools("work")
                        .backgroundToolWakeups(hostAllows)
                        .asyncToolTimeout(Duration.ofSeconds(20))
                        .build()) {
            var first = run(agent);
            String receipt =
                    first.stream()
                            .filter(ToolResultTextDeltaEvent.class::isInstance)
                            .map(ToolResultTextDeltaEvent.class::cast)
                            .map(ToolResultTextDeltaEvent::getDelta)
                            .filter(text -> text.contains("status: accepted"))
                            .findFirst()
                            .orElseThrow();
            assertTrue(receipt.contains("task_id: "));
            assertEquals(1, foregroundCalls.get());
            assertTrue(bus.backgroundWakeups().block(TEST_TIMEOUT).isEmpty());

            actualResult.emitValue(
                    ToolResultBlock.success("latched tool output"),
                    Sinks.EmitFailureHandler.FAIL_FAST);
            var completion = awaitCompletion(bus);
            assertEquals(1, calls.get());
            assertTrue(receipt.contains(completion.executionId()));
            assertEquals(expectedWake, completion.wake());
            assertEquals(expectedWake, !bus.backgroundWakeups().block(TEST_TIMEOUT).isEmpty());
            run(agent);
            assertTrue(
                    model.latest.get().stream()
                            .map(Msg::getTextContent)
                            .anyMatch(text -> text.contains("latched tool output")));
        }
    }

    @Test
    void permissionGatePrecedesBackgroundDispatch() {
        var calls = new AtomicInteger();
        var toolkit = new Toolkit();
        toolkit.registerAgentTool(
                tool(
                        "work",
                        false,
                        param -> {
                            calls.incrementAndGet();
                            return Mono.just(ToolResultBlock.success("should require approval"));
                        }));
        var model =
                new ScriptedModel(
                        List.of(use("bg", "work", Map.of("value", "a", "background", true))));
        var bus = bus();
        try (var agent =
                HarnessAgent.builder()
                        .name("background-permission")
                        .model(model)
                        .workspace(workspace)
                        .toolkit(toolkit)
                        .messageBus(bus)
                        .backgroundTools("work")
                        .permissionContext(PermissionContextState.builder().build())
                        .build()) {
            var events = run(agent);
            assertTrue(events.stream().anyMatch(RequireUserConfirmEvent.class::isInstance));
            assertEquals(0, calls.get());
            assertTrue(bus.backgroundWakeups().block(TEST_TIMEOUT).isEmpty());
        }
    }

    @Test
    void legacyBatchTimeoutKeepsTheProactiveReceiptWhenForegroundOffloads() {
        var background = Sinks.<ToolResultBlock>one();
        var foreground = Sinks.<ToolResultBlock>one();
        var toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
        toolkit.registerAgentTool(tool("work", true, param -> background.asMono()));
        toolkit.registerAgentTool(tool("foreground", true, param -> foreground.asMono()));
        var model =
                new ScriptedModel(
                        List.of(
                                use("fg", "foreground", Map.of("value", "b")),
                                use(
                                        "bg",
                                        "work",
                                        Map.of(
                                                "value",
                                                "a",
                                                "background",
                                                true,
                                                "wake_on_completion",
                                                false))));
        var bus = bus();
        try (var agent =
                HarnessAgent.builder()
                        .name("background-mixed-timeout")
                        .model(model)
                        .workspace(workspace)
                        .toolkit(toolkit)
                        .messageBus(bus)
                        .backgroundTools("work")
                        .asyncToolTimeout(Duration.ofSeconds(1))
                        .build()) {
            run(agent);
            var results =
                    model.latest.get().stream()
                            .flatMap(msg -> msg.getContentBlocks(ToolResultBlock.class).stream())
                            .toList();
            assertEquals(1, results.stream().filter(result -> result.getId().equals("bg")).count());
            assertTrue(
                    results.stream()
                            .filter(result -> result.getId().equals("bg"))
                            .flatMap(result -> result.getOutput().stream())
                            .anyMatch(
                                    block ->
                                            block instanceof TextBlock text
                                                    && text.getText()
                                                            .contains("status: accepted")));
            assertTrue(results.stream().anyMatch(result -> result.getId().equals("fg")));
        } finally {
            foreground.tryEmitValue(ToolResultBlock.success("legacy finished"));
            background.tryEmitValue(ToolResultBlock.success("explicit finished"));
        }
    }

    @Test
    void omittedBackgroundFlagUsesForegroundToolExecution() {
        var toolkit = new Toolkit();
        toolkit.registerAgentTool(
                tool(
                        "work",
                        true,
                        param -> {
                            assertEquals(Map.of("value", "a"), param.getInput());
                            return Mono.just(ToolResultBlock.success("original tool output"));
                        }));
        var model = new ScriptedModel(List.of(use("sync", "work", Map.of("value", "a"))));
        var bus = bus();
        try (var agent =
                HarnessAgent.builder()
                        .name("foreground-mode")
                        .model(model)
                        .workspace(workspace)
                        .toolkit(toolkit)
                        .messageBus(bus)
                        .backgroundTools("work")
                        .build()) {
            var events = run(agent);
            assertTrue(
                    events.stream()
                            .filter(ToolResultTextDeltaEvent.class::isInstance)
                            .map(ToolResultTextDeltaEvent.class::cast)
                            .anyMatch(delta -> delta.getDelta().contains("original tool output")));
            assertTrue(bus.backgroundWakeups().block(TEST_TIMEOUT).isEmpty());
        }
    }

    private MessageBus bus() {
        return new WorkspaceMessageBus(new LocalFilesystem(workspace), ".agentscope/test-bus");
    }

    private MessageBus.BackgroundCompletion awaitCompletion(MessageBus bus) {
        return Flux.interval(Duration.ZERO, Duration.ofMillis(20))
                .concatMap(tick -> bus.backgroundCompletions("owner", session, 10))
                .filter(entries -> !entries.isEmpty())
                .map(entries -> entries.get(0))
                .next()
                .block(TEST_TIMEOUT);
    }

    private List<AgentEvent> run(HarnessAgent agent) {
        return agent.streamEvents(
                        List.of(UserMessage.builder().textContent("run").build()),
                        RuntimeContext.builder().userId("owner").sessionId(session).build())
                .collectList()
                .block(TEST_TIMEOUT);
    }

    private static ToolUseBlock use(String id, String name, Map<String, Object> input) {
        return ToolUseBlock.builder().id(id).name(name).input(input).build();
    }

    private static ToolBase tool(
            String name,
            boolean readOnly,
            java.util.function.Function<ToolCallParam, Mono<ToolResultBlock>> invoke) {
        return new ToolBase(
                ToolBase.builder()
                        .name(name)
                        .description("Test tool")
                        .readOnly(readOnly)
                        .concurrencySafe(true)
                        .inputSchema(
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        Map.of("value", Map.of("type", "string")),
                                        "additionalProperties",
                                        false))) {
            @Override
            public Mono<PermissionDecision> checkPermissions(
                    Map<String, Object> input, PermissionContextState context) {
                return readOnly
                        ? super.checkPermissions(input, context)
                        : Mono.just(PermissionDecision.ask("approve this test tool"));
            }

            @Override
            public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                return invoke.apply(param);
            }
        };
    }

    private static final class ScriptedModel implements Model {
        private final List<ToolUseBlock> toolCalls;
        private final AtomicInteger attempts = new AtomicInteger();
        private final AtomicReference<List<Msg>> latest = new AtomicReference<>();

        ScriptedModel(List<ToolUseBlock> toolCalls) {
            this.toolCalls = toolCalls;
        }

        public String getModelName() {
            return "background-fixture";
        }

        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            latest.set(List.copyOf(messages));
            if (attempts.getAndIncrement() == 0) {
                for (var tool : tools) {
                    if (!tool.getName().equals("work") && !tool.getName().equals("foreground"))
                        continue;
                    boolean optedIn =
                            ((Map<?, ?>) tool.getParameters().get("properties"))
                                    .containsKey("background");
                    if (tool.getName().equals("work")) assertTrue(optedIn);
                    else assertFalse(optedIn);
                }
                return Flux.just(ChatResponse.builder().content(List.copyOf(toolCalls)).build());
            }
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text("done").build()))
                            .build());
        }
    }
}
