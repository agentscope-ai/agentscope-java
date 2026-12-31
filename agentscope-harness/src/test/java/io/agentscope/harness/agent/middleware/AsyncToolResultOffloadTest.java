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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.test.MockModel;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.bus.AsyncToolRecord;
import io.agentscope.harness.agent.bus.AsyncToolRegistry;
import io.agentscope.harness.agent.bus.BusEntry;
import io.agentscope.harness.agent.bus.MessageBus;
import io.agentscope.harness.agent.bus.WorkspaceMessageBus;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.model.WriteResult;
import io.agentscope.harness.agent.memory.compaction.ToolResultEvictionConfig;
import io.agentscope.harness.agent.subagent.task.TaskRepository;
import io.agentscope.harness.agent.workspace.LocalFsMode;
import io.agentscope.harness.agent.workspace.PathPolicy;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

class AsyncToolResultOffloadTest {
    private static final String LARGE = "HEAD-" + "private-middle-".repeat(1000) + "-TAIL";
    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final Pattern PATH = Pattern.compile("saved to `([^`]+)`");
    @TempDir Path tempDir;
    private LocalFilesystem fs;
    private MessageBus bus;
    private Agent agent;
    private RuntimeContext ctx;

    @BeforeEach
    void setUp() {
        fs = new LocalFilesystem(tempDir, true, 10);
        bus =
                new WorkspaceMessageBus(
                        new LocalFilesystem(tempDir.resolve("bus"), true, 10), "/bus");
        agent = mock(Agent.class);
        when(agent.getName()).thenReturn("test-agent");
        ctx = context("alice", "session-1");
    }

    @Test
    void archivesEachCallAndRetainsPrefixStreamedBeforeTimeout() throws Exception {
        var middleware = middleware(fs, config());
        var first = call("a", "execute");
        var second = call("b", "execute");
        var small = call("c", "small");
        var tail =
                start(
                        middleware,
                        ctx,
                        List.of(first, second, small),
                        Flux.just(delta("a", "HEAD-")));
        tail.tryEmitNext(delta("a", LARGE.substring(5))).orThrow();
        tail.tryEmitNext(delta("b", "OTHER-" + LARGE)).orThrow();
        tail.tryEmitNext(delta("c", "small result")).orThrow();
        tail.tryEmitNext(delta("a", "-suffix")).orThrow();
        tail.tryEmitComplete().orThrow();

        String hint = awaitHint(ctx);
        assertTrue(hint.length() < 1500, hint);
        assertFalse(hint.contains("private-middle-"));
        assertTrue(hint.contains("small result"));
        assertTrue(hint.contains("(id=a)"));
        assertTrue(hint.contains("(id=b)"));
        var matcher = PATH.matcher(hint);
        assertTrue(matcher.find());
        String firstPath = matcher.group(1);
        assertTrue(matcher.find());
        String secondPath = matcher.group(1);
        assertNotEquals(firstPath, secondPath);
        assertEquals(LARGE + "-suffix", read(ctx, firstPath));
        assertEquals("OTHER-" + LARGE, read(ctx, secondPath));
        assertFalse(matcher.find(), "one archive reference per call, not per delta");
        awaitWakeup();
    }

    @ParameterizedTest
    @ValueSource(strings = {"small", "threshold", "excluded", "nonEvictable", "disabled"})
    void preservesInlineResultsAndPolicyExemptions(String mode) throws Exception {
        AbstractFilesystem storage = mock(AbstractFilesystem.class);
        ToolResultEvictionConfig policy = config();
        String output = LARGE;
        if (mode.equals("small")) output = "small result";
        if (mode.equals("threshold")) output = "x".repeat(100);
        if (mode.equals("excluded")) {
            policy =
                    ToolResultEvictionConfig.builder()
                            .maxResultChars(100)
                            .previewChars(5)
                            .excludedToolNames(Set.of("execute"))
                            .build();
        }
        if (mode.equals("nonEvictable")) {
            Toolkit toolkit = mock(Toolkit.class);
            AgentTool tool = mock(AgentTool.class);
            when(agent.getToolkit()).thenReturn(toolkit);
            when(toolkit.getToolNames()).thenReturn(Set.of("execute"));
            when(toolkit.getTool("execute")).thenReturn(tool);
            when(tool.isEvictable()).thenReturn(false);
        }
        var middleware =
                mode.equals("disabled")
                        ? new AsyncToolMiddleware(bus, Duration.ofMillis(10))
                        : middleware(storage, policy);
        var tail = start(middleware, ctx, List.of(call("a", "execute")), Flux.empty());
        tail.tryEmitNext(delta("a", output)).orThrow();
        tail.tryEmitComplete().orThrow();
        assertEquals(
                "<system-reminder>Tool 'execute' running in background has completed.\n\n"
                        + "Result:\n\n"
                        + output
                        + "</system-reminder>",
                awaitHint(ctx));
        verifyNoInteractions(storage);
    }

    @ParameterizedTest
    @CsvSource({"2, suffix", "3, suffix", "4, suffix", "2, ''", "3, ''", "4, ''"})
    void disabledEvictionRetainsOnlyPostTimeoutOutput(int constructorArity, String suffix)
            throws Exception {
        AsyncToolRegistry registry = mock(AsyncToolRegistry.class);
        String expected = suffix.isEmpty() ? "(no output)" : suffix;
        if (constructorArity != 2) {
            when(registry.register(any(AsyncToolRecord.class))).thenReturn(Mono.empty());
            when(registry.complete(eq("a"), anyString())).thenReturn(Mono.empty());
        }
        var middleware =
                switch (constructorArity) {
                    case 2 -> new AsyncToolMiddleware(bus, Duration.ofMillis(10));
                    case 3 -> new AsyncToolMiddleware(bus, Duration.ofMillis(10), registry);
                    default -> new AsyncToolMiddleware(bus, Duration.ofMillis(10), registry, null);
                };
        Sinks.Many<AgentEvent> tail = Sinks.many().unicast().onBackpressureBuffer();
        List<AgentEvent> foreground =
                middleware
                        .onActing(
                                agent,
                                ctx,
                                new ActingInput(List.of(call("a", "execute"))),
                                ignored ->
                                        Flux.<AgentEvent>just(delta("a", "prefix"))
                                                .concatWith(tail.asFlux()))
                        .collectList()
                        .block(WAIT);
        assertEquals(
                1,
                foreground.stream()
                        .filter(
                                event ->
                                        event instanceof ToolResultTextDeltaEvent delta
                                                && delta.getDelta().equals("prefix"))
                        .count());
        if (!suffix.isEmpty()) tail.tryEmitNext(delta("a", suffix)).orThrow();
        tail.tryEmitComplete().orThrow();
        assertEquals(
                "<system-reminder>Tool 'execute' running in background has completed.\n\n"
                        + "Result:\n\n"
                        + expected
                        + "</system-reminder>",
                awaitHint(ctx));
        if (constructorArity == 2) verifyNoInteractions(registry);
        else verify(registry).complete("a", expected);
        assertFalse(fs.exists(ctx, "large_tool_results"));
        awaitWakeup();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failedArchivePreservesTheOriginalAndWakeup(boolean throwsError) throws Exception {
        AbstractFilesystem storage = mock(AbstractFilesystem.class);
        if (throwsError) {
            when(storage.write(same(ctx), anyString(), eq(LARGE)))
                    .thenThrow(new IllegalStateException("sandbox was released"));
        } else {
            when(storage.write(same(ctx), anyString(), eq(LARGE)))
                    .thenReturn(WriteResult.fail("storage unavailable"));
        }
        var tail =
                start(
                        middleware(storage, config()),
                        ctx,
                        List.of(call("a", "execute")),
                        Flux.empty());
        tail.tryEmitNext(delta("a", LARGE)).orThrow();
        tail.tryEmitComplete().orThrow();
        String hint = awaitHint(ctx);
        assertTrue(hint.contains(LARGE));
        assertFalse(PATH.matcher(hint).find(), "failed writes must not produce a recovery pointer");
        awaitWakeup();
        verify(storage).write(same(ctx), anyString(), eq(LARGE));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"unknown-call"})
    void missingSingleCallIdCanBeArchivedButUnknownAttributionStaysInline(String id)
            throws Exception {
        var tail =
                start(middleware(fs, config()), ctx, List.of(call("a", "execute")), Flux.empty());
        tail.tryEmitNext(delta(id, LARGE)).orThrow();
        tail.tryEmitComplete().orThrow();
        String hint = awaitHint(ctx);
        if (id == null || id.isEmpty()) {
            assertEquals(LARGE, read(ctx, archivePath(hint)));
            assertFalse(hint.contains("private-middle-"));
        } else {
            assertTrue(hint.contains(LARGE));
            assertFalse(PATH.matcher(hint).find());
        }
    }

    @ParameterizedTest
    @CsvSource({
        "false, false, false, 1, 0",
        "true, false, false, 1, 1",
        "true, true, false, 1, 0",
        "true, false, true, 0, 0"
    })
    void offloadingPreservesQuietReceiptAndSuppressedCompletionPolicy(
            boolean wake, boolean receipt, boolean suppress, int hints, int wakeups) {
        var context =
                RuntimeContext.builder(ctx)
                        .put(TaskRepository.SUPPRESS_COMPLETION_CALLBACK, suppress)
                        .build();
        var tool = new ToolUseBlock("a", "agent_send", Map.of("wake_on_completion", wake));
        String text = LARGE + (receipt ? "\nstatus: accepted\ntask_id: child\n" : "");
        // Exercise the complete delivery policy synchronously so absence of a wakeup is checked
        // after the method returns, rather than racing a still-running scheduler task.
        middleware(fs, config())
                .deliverBackgroundResult(List.of(delta("a", text)), List.of(tool), agent, context);
        var entries = bus.inboxDrain(context.getSessionId(), 10).block();
        assertEquals(hints, entries.size());
        assertEquals(wakeups, bus.queueDrain("agentscope:wakeups", 10).block().size());
        if (!suppress) {
            String hint = entries.get(0).payload().get("hint").toString();
            assertEquals(text, read(context, archivePath(hint)));
            if (receipt)
                assertFalse(
                        hint.contains("status: accepted"),
                        "receipt decision uses the original, not its preview");
        } else {
            assertFalse(fs.exists(context, "large_tool_results"));
        }
    }

    @Test
    void archiveRunsOffTheCompletionThread() throws Exception {
        AbstractFilesystem storage = mock(AbstractFilesystem.class);
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Thread> writer = new AtomicReference<>();
        when(storage.write(same(ctx), anyString(), eq(LARGE)))
                .thenAnswer(
                        ignored -> {
                            writer.set(Thread.currentThread());
                            writing.countDown();
                            assertTrue(release.await(10, TimeUnit.SECONDS));
                            return WriteResult.fail("exercise fallback after slow storage");
                        });
        var tail =
                start(
                        middleware(storage, config()),
                        ctx,
                        List.of(call("a", "execute")),
                        Flux.empty());
        try {
            tail.tryEmitNext(delta("a", LARGE)).orThrow();
            tail.tryEmitComplete().orThrow();
            assertTrue(writing.await(10, TimeUnit.SECONDS));
            assertNotSame(Thread.currentThread(), writer.get());
        } finally {
            release.countDown();
        }
        assertTrue(awaitHint(ctx).contains(LARGE));
    }

    @Test
    void sameCallAndContentUseDistinctUserAndSessionArchives() throws Exception {
        LocalFilesystem isolated =
                new LocalFilesystem(
                        tempDir.resolve("isolated"),
                        LocalFsMode.SANDBOXED,
                        PathPolicy.empty(),
                        10,
                        rc -> List.of(rc.getUserId(), rc.getSessionId()));
        var middleware = middleware(isolated, config());
        var aliceFirst = context("alice", "s1");
        var aliceSecond = context("alice", "s2");
        var bob = context("bob", "s3");
        String firstPath = null;
        for (RuntimeContext context : List.of(aliceFirst, aliceSecond, bob)) {
            var tail =
                    start(middleware, context, List.of(call("same-call", "execute")), Flux.empty());
            tail.tryEmitNext(delta("same-call", LARGE)).orThrow();
            tail.tryEmitComplete().orThrow();
            String path = archivePath(awaitHint(context));
            assertEquals(LARGE, isolated.read(context, path, 0, 0).fileData().content());
            if (firstPath == null) firstPath = path;
            else {
                assertNotEquals(firstPath, path);
                assertFalse(isolated.read(context, firstPath, 0, 0).isSuccess());
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"true, false", "false, false", "true, true"})
    void harnessBuilderDeliversConfiguredCompletionToModelAndHistory(
            boolean evictionEnabled, boolean journalEnabled) throws Exception {
        Sinks.One<ToolResultBlock> completion = Sinks.one();
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new DeferredTool(completion));
        AtomicInteger requests = new AtomicInteger();
        CountDownLatch reasoning = new CountDownLatch(1);
        CountDownLatch finishReasoning = new CountDownLatch(1);
        MockModel model =
                new MockModel(
                        messages -> {
                            int request = requests.getAndIncrement();
                            if (journalEnabled && request == 1) {
                                reasoning.countDown();
                                try {
                                    assertTrue(finishReasoning.await(10, TimeUnit.SECONDS));
                                } catch (InterruptedException error) {
                                    Thread.currentThread().interrupt();
                                    throw new AssertionError(error);
                                }
                            }
                            return List.of(
                                    ChatResponse.builder()
                                            .content(
                                                    request == 0
                                                            ? List.of(call("call-1", "long_output"))
                                                            : List.of(
                                                                    TextBlock.builder()
                                                                            .text("ack")
                                                                            .build()))
                                            .build());
                        });
        RuntimeContext context =
                RuntimeContext.builder().userId("alice").sessionId("model-session").build();
        var builder =
                HarnessAgent.builder()
                        .name("offload-agent")
                        .model(model)
                        .toolkit(toolkit)
                        .workspace(tempDir)
                        .abstractFilesystem(fs)
                        .messageBus(bus)
                        .stateStore(new InMemoryAgentStateStore())
                        .disableMemoryHooks()
                        .disableSubagents()
                        .asyncToolTimeout(Duration.ofMillis(10))
                        .toolResultEviction(config())
                        .journalEnabled(journalEnabled);
        if (!evictionEnabled) builder.disableToolResultEviction();
        try (HarnessAgent harness = builder.build()) {
            // Native journals currently reject action settlements after the turn closes.
            // Keep that turn active for the journal case; snapshot mode also covers a result
            // completing after the original call has returned.
            Mono<Msg> firstCall =
                    harness.call(UserMessage.builder().textContent("run the tool").build(), context)
                            .subscribeOn(Schedulers.boundedElastic())
                            .cache();
            firstCall.subscribe();
            String hint;
            BusEntry entry;
            try {
                if (journalEnabled) assertTrue(reasoning.await(10, TimeUnit.SECONDS));
                else firstCall.block(WAIT);
                completion.tryEmitValue(ToolResultBlock.text(LARGE)).orThrow();
                entry = awaitEntry(context);
                hint = entry.payload().get("hint").toString();
            } finally {
                finishReasoning.countDown();
            }
            firstCall.block(WAIT);
            String marker;
            if (evictionEnabled) {
                assertTrue(hint.length() < 800);
                marker = archivePath(hint);
                assertEquals(LARGE, read(context, marker));
            } else {
                assertTrue(hint.contains(LARGE));
                assertFalse(PATH.matcher(hint).find());
                marker = "private-middle-";
            }
            bus.inboxPush(context.getSessionId(), entry.payload()).block();
            harness.call(UserMessage.builder().textContent("check completion").build(), context)
                    .block(WAIT);
            List<Msg> seen = model.getLastMessages();
            assertEquals(1, seen.stream().filter(m -> m.getTextContent().contains(marker)).count());
            assertTrue(
                    seen.stream()
                            .map(Msg::getTextContent)
                            .anyMatch(
                                    t ->
                                            t.contains(
                                                    "Automated background event from"
                                                            + " tool_output.")));
            if (evictionEnabled) {
                assertFalse(
                        seen.stream()
                                .map(Msg::getTextContent)
                                .anyMatch(t -> t.contains("private-middle-")));
                assertTrue(
                        seen.stream().mapToInt(m -> m.getTextContent().length()).sum()
                                < LARGE.length());
            }
            assertEquals(
                    1,
                    harness
                            .getDelegate()
                            .getAgentState("alice", "model-session")
                            .getContext()
                            .stream()
                            .filter(m -> m.getTextContent().contains(marker))
                            .count());
        }
    }

    public static class DeferredTool {
        private final Sinks.One<ToolResultBlock> completion;

        DeferredTool(Sinks.One<ToolResultBlock> completion) {
            this.completion = completion;
        }

        @Tool(name = "long_output", description = "Return a long diagnostic log")
        public Mono<ToolResultBlock> run() {
            return completion.asMono();
        }
    }

    private AsyncToolMiddleware middleware(
            AbstractFilesystem storage, ToolResultEvictionConfig config) {
        return new AsyncToolMiddleware(
                bus,
                Duration.ofMillis(10),
                null,
                new ToolResultEvictionMiddleware(storage, config));
    }

    private Sinks.Many<AgentEvent> start(
            AsyncToolMiddleware middleware,
            RuntimeContext context,
            List<ToolUseBlock> calls,
            Flux<AgentEvent> prefix) {
        Sinks.Many<AgentEvent> tail = Sinks.many().unicast().onBackpressureBuffer();
        middleware
                .onActing(
                        agent,
                        context,
                        new ActingInput(calls),
                        ignored -> prefix.concatWith(tail.asFlux()))
                .blockLast(WAIT);
        return tail;
    }

    private BusEntry awaitEntry(RuntimeContext context) throws Exception {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            List<BusEntry> entries = bus.inboxDrain(context.getSessionId(), 10).block();
            if (!entries.isEmpty()) return entries.get(0);
            Thread.sleep(10);
        }
        throw new AssertionError("Background completion did not reach inbox");
    }

    private void awaitWakeup() throws Exception {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            if (!bus.queueDrain("agentscope:wakeups", 10).block().isEmpty()) return;
            Thread.sleep(10);
        }
        throw new AssertionError("Background completion did not enqueue wakeup");
    }

    private String awaitHint(RuntimeContext context) throws Exception {
        return awaitEntry(context).payload().get("hint").toString();
    }

    private String read(RuntimeContext context, String path) {
        var result = fs.read(context, path, 0, 0);
        assertTrue(result.isSuccess(), result.error());
        return result.fileData().content();
    }

    private static String archivePath(String hint) {
        var matcher = PATH.matcher(hint);
        assertTrue(matcher.find(), hint);
        return matcher.group(1);
    }

    private static ToolUseBlock call(String id, String name) {
        return new ToolUseBlock(id, name, Map.of());
    }

    private static ToolResultTextDeltaEvent delta(String id, String text) {
        return new ToolResultTextDeltaEvent("reply", id, "execute", text);
    }

    private static RuntimeContext context(String user, String session) {
        return RuntimeContext.builder()
                .userId(user)
                .sessionId(session)
                .agentState(AgentState.builder().build())
                .build();
    }

    private static ToolResultEvictionConfig config() {
        return ToolResultEvictionConfig.builder().maxResultChars(100).previewChars(5).build();
    }
}
