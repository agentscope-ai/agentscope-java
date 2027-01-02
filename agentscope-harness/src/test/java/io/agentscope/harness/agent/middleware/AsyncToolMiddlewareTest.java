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
package io.agentscope.harness.agent.middleware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultStartEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.harness.agent.bus.AsyncToolRecord;
import io.agentscope.harness.agent.bus.BusEntry;
import io.agentscope.harness.agent.bus.MessageBus;
import io.agentscope.harness.agent.bus.WorkspaceAsyncToolRegistry;
import io.agentscope.harness.agent.bus.WorkspaceMessageBus;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.model.ListingResult;
import io.agentscope.harness.agent.filesystem.model.LsResult;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

class AsyncToolMiddlewareTest {

    @org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir;
    private MessageBus bus;
    private AgentState agentState;
    private RuntimeContext ctx;

    @BeforeEach
    void setUp() {
        io.agentscope.harness.agent.filesystem.local.LocalFilesystem fs =
                new io.agentscope.harness.agent.filesystem.local.LocalFilesystem(tempDir, true, 10);
        bus = new WorkspaceMessageBus(fs, "/bus");
        agentState = AgentState.builder().build();
        agentState.setReplyId("reply-1");
        ctx = RuntimeContext.builder().sessionId("session-1").agentState(agentState).build();
    }

    @Test
    void toolCompletesBeforeTimeout_passesThrough() {
        AsyncToolMiddleware middleware = new AsyncToolMiddleware(bus, Duration.ofSeconds(5));

        ToolUseBlock tool = ToolUseBlock.builder().id("t1").name("fast_tool").build();
        ActingInput input = new ActingInput(List.of(tool));

        Flux<AgentEvent> downstream =
                Flux.just(
                        new ToolResultStartEvent("r1", "t1", "fast_tool"),
                        new ToolResultTextDeltaEvent("r1", "t1", "fast_tool", "result text"),
                        new ToolResultEndEvent("r1", "t1", "fast_tool", ToolResultState.SUCCESS));

        List<AgentEvent> events =
                middleware
                        .onActing(stubAgent(), ctx, input, next -> downstream)
                        .collectList()
                        .block();

        assertEquals(3, events.size());
        assertTrue(events.get(0) instanceof ToolResultStartEvent);
        assertTrue(events.get(1) instanceof ToolResultTextDeltaEvent);
        assertTrue(events.get(2) instanceof ToolResultEndEvent);

        ToolResultTextDeltaEvent delta = (ToolResultTextDeltaEvent) events.get(1);
        assertEquals("result text", delta.getDelta());

        List<BusEntry> inbox = bus.inboxDrain("session-1", 100).block();
        assertTrue(inbox.isEmpty());
    }

    @Test
    void toolExceedsTimeout_emitsPlaceholderAndOffloads() throws Exception {
        AsyncToolMiddleware middleware = new AsyncToolMiddleware(bus, Duration.ofMillis(200));

        ToolUseBlock tool = ToolUseBlock.builder().id("t1").name("slow_tool").build();
        ActingInput input = new ActingInput(List.of(tool));

        Flux<AgentEvent> slowDownstream =
                Flux.just((AgentEvent) new ToolResultStartEvent("r1", "t1", "slow_tool"))
                        .concatWith(
                                Mono.delay(Duration.ofSeconds(2))
                                        .thenMany(
                                                Flux.just(
                                                        new ToolResultTextDeltaEvent(
                                                                "r1",
                                                                "t1",
                                                                "slow_tool",
                                                                "slow result"),
                                                        new ToolResultEndEvent(
                                                                "r1",
                                                                "t1",
                                                                "slow_tool",
                                                                ToolResultState.SUCCESS))));

        List<AgentEvent> events =
                middleware
                        .onActing(stubAgent(), ctx, input, next -> slowDownstream)
                        .collectList()
                        .block();

        boolean hasPlaceholder =
                events.stream()
                        .anyMatch(
                                e ->
                                        e instanceof ToolResultTextDeltaEvent d
                                                && d.getDelta().contains("running in background"));
        assertTrue(hasPlaceholder, "Should emit placeholder text delta");

        boolean hasEnd =
                events.stream()
                        .anyMatch(
                                e ->
                                        e instanceof ToolResultEndEvent end
                                                && end.getState() == ToolResultState.SUCCESS);
        assertTrue(hasEnd, "Should emit end event");

        assertFalse(agentState.getContext().isEmpty(), "Placeholder should be written to context");

        // The background continuation lands in the inbox ~2s after the offload (Mono.delay
        // above); poll for it instead of a fixed sleep so the test returns as soon as the
        // push arrives and slow machines still get the full window.
        List<BusEntry> inbox = List.of();
        long deadline = System.currentTimeMillis() + 5_000;
        while (inbox.isEmpty() && System.currentTimeMillis() < deadline) {
            inbox = bus.inboxDrain("session-1", 100).block();
            if (inbox.isEmpty()) {
                Thread.sleep(50);
            }
        }
        assertFalse(inbox.isEmpty(), "Background result should be pushed to inbox");

        String hint = inbox.get(0).payload().get("hint").toString();
        assertTrue(hint.contains("slow result"), "Inbox should contain the actual result");
    }

    @ParameterizedTest
    @CsvSource({"true, COMPLETED, 1", "false, FAILED, 0"})
    void settlesOffloadedCallEvenWhenRegistryRootListingIsTruncated(
            boolean success, String status, int expectedHints) throws Exception {
        var fs =
                new LocalFilesystem(tempDir, true) {
                    @Override
                    public ListingResult<LsResult> lsDetailed(RuntimeContext context, String path) {
                        return "/registry".equals(path)
                                ? new ListingResult<>(LsResult.fail("output limit"), true)
                                : super.lsDetailed(context, path);
                    }
                };
        var callbacks = new java.util.ArrayList<String>();
        var release = Sinks.<Void>empty();
        var registry =
                new WorkspaceAsyncToolRegistry(fs, "/registry") {
                    @Override
                    public Mono<Void> complete(String id, String result) {
                        callbacks.add("complete:" + id + ":" + result);
                        return release.asMono().then(super.complete(id, result));
                    }

                    @Override
                    public Mono<Void> fail(String id, String error) {
                        callbacks.add("fail:" + id + ":" + error);
                        return super.fail(id, error);
                    }
                };
        var other =
                new AsyncToolRecord(
                        "t", "other", "tool", "t", AsyncToolRecord.RUNNING, Instant.EPOCH);
        registry.register(other).block();
        var middleware = new AsyncToolMiddleware(bus, Duration.ofMillis(10), registry);
        var signal = Sinks.<AgentEvent>one();
        var input = new ActingInput(List.of(new ToolUseBlock("t", "tool", Map.of())));
        middleware
                .onActing(stubAgent(), ctx, input, ignored -> signal.asMono().flux())
                .blockLast(Duration.ofSeconds(5));
        if (success) {
            signal.tryEmitValue(new ToolResultTextDeltaEvent("r", "t", "tool", "finished"))
                    .orThrow();
        } else {
            signal.tryEmitError(new IllegalStateException("tool failed")).orThrow();
        }

        assertEquals(List.of(success ? "complete:t:finished" : "fail:t:tool failed"), callbacks);
        assertTrue(bus.inboxDrain("session-1", 10).block().isEmpty());
        release.tryEmitEmpty().orThrow();

        var stored = Files.readString(tempDir.resolve("registry/session-1/t.json"));
        assertEquals(
                status, JsonUtils.getJsonCodec().fromJson(stored, AsyncToolRecord.class).status());
        assertEquals(List.of(other), registry.findStale("other", Duration.ZERO).block());
        assertEquals(expectedHints, bus.inboxDrain("session-1", 10).block().size());
        assertEquals(expectedHints, bus.queueDrain("agentscope:wakeups", 10).block().size());
        assertTrue(bus.inboxDrain("session-1", 10).block().isEmpty());
    }

    @ParameterizedTest
    @CsvSource({
        "agent_spawn, false, agent_send, false, false, 1, 0",
        "agent_send, false, agent_spawn, true, false, 1, 1",
        "agent_send, false, ordinary_tool, false, false, 1, 1",
        "agent_send, true, agent_spawn, true, true, 0, 0"
    })
    void offloadedBatchRespectsSubagentCompletionPolicy(
            String first,
            boolean firstWake,
            String second,
            boolean secondWake,
            boolean suppressed,
            int hints,
            int wakeups) {
        var input =
                new ActingInput(
                        List.of(
                                new ToolUseBlock(
                                        "a", first, Map.of("wake_on_completion", firstWake)),
                                new ToolUseBlock(
                                        "b", second, Map.of("wake_on_completion", secondWake))));
        var completion = reactor.core.publisher.Sinks.<AgentEvent>one();
        var middleware = new AsyncToolMiddleware(bus, Duration.ofMillis(10));
        var context =
                RuntimeContext.builder(ctx)
                        .put(
                                io.agentscope.harness.agent.subagent.task.TaskRepository
                                        .SUPPRESS_COMPLETION_CALLBACK,
                                suppressed)
                        .build();
        middleware
                .onActing(stubAgent(), context, input, ignored -> completion.asMono().flux())
                .blockLast(Duration.ofSeconds(5));
        completion
                .tryEmitValue(new ToolResultTextDeltaEvent("r", "a", first, "finished"))
                .orThrow();
        assertEquals(hints, bus.inboxDrain("session-1", 10).block().size());
        assertEquals(wakeups, bus.queueDrain("agentscope:wakeups", 10).block().size());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"accepted", "timeout_promoted"})
    void anOffloadedSubagentReceiptCanBeReadWithoutWakingBeforeCompletion(String status) {
        var call = new ToolUseBlock("call", "agent_send", Map.of("wake_on_completion", true));
        var completion = reactor.core.publisher.Sinks.<AgentEvent>one();
        var middleware = new AsyncToolMiddleware(bus, Duration.ofMillis(10));
        middleware
                .onActing(
                        stubAgent(),
                        ctx,
                        new ActingInput(List.of(call)),
                        input -> completion.asMono().flux())
                .blockLast(Duration.ofSeconds(5));
        completion
                .tryEmitValue(
                        new ToolResultTextDeltaEvent(
                                "reply",
                                "call",
                                "agent_send",
                                "status: " + status + "\ntask_id: child_task"))
                .orThrow();
        assertEquals(1, bus.inboxDrain("session-1", 10).block().size());
        assertTrue(bus.queueDrain("agentscope:wakeups", 10).block().isEmpty());
    }

    private static io.agentscope.core.agent.Agent stubAgent() {
        return new io.agentscope.core.agent.Agent() {
            @Override
            public String getAgentId() {
                return "test-agent-id";
            }

            @Override
            public String getName() {
                return "TestAgent";
            }

            @Override
            public void interrupt() {}

            @Override
            public void interrupt(Msg msg) {}

            @Override
            public io.agentscope.core.state.AgentState getAgentState() {
                return null;
            }

            @Override
            public Mono<Msg> call(List<Msg> msgs) {
                return Mono.empty();
            }

            @Override
            public Mono<Msg> call(List<Msg> msgs, Class<?> structuredModel) {
                return Mono.empty();
            }

            @Override
            public Mono<Msg> call(List<Msg> msgs, com.fasterxml.jackson.databind.JsonNode schema) {
                return Mono.empty();
            }

            @Override
            public Flux<io.agentscope.core.agent.Event> stream(
                    List<Msg> msgs, io.agentscope.core.agent.StreamOptions options) {
                return Flux.empty();
            }

            @Override
            public Flux<io.agentscope.core.agent.Event> stream(
                    List<Msg> msgs, io.agentscope.core.agent.StreamOptions options, Class<?> m) {
                return Flux.empty();
            }

            @Override
            public Flux<io.agentscope.core.agent.Event> stream(
                    List<Msg> msgs,
                    io.agentscope.core.agent.StreamOptions options,
                    com.fasterxml.jackson.databind.JsonNode schema) {
                return Flux.empty();
            }

            @Override
            public Mono<Void> observe(Msg msg) {
                return Mono.empty();
            }

            @Override
            public Mono<Void> observe(List<Msg> msgs) {
                return Mono.empty();
            }
        };
    }
}
