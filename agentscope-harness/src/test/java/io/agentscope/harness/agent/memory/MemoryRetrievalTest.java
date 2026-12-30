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
package io.agentscope.harness.agent.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.journal.InvocationRecorder;
import io.agentscope.core.journal.ModelCallPolicy;
import io.agentscope.core.message.HintBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.middleware.ModelRequestPreparer.Purpose;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelUtils;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.context.ContextItem;
import io.agentscope.harness.agent.context.ContextPolicy;
import io.agentscope.harness.agent.context.ContextTokenEstimator;
import io.agentscope.harness.agent.context.HarnessContextBuilder;
import io.agentscope.harness.agent.context.WorkspaceContextMaterials;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.spec.RemoteFilesystemSpec;
import io.agentscope.harness.agent.middleware.ContextConventionsMiddleware;
import io.agentscope.harness.agent.middleware.WorkspaceContextMiddleware.MemoryWindow;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

class MemoryRetrievalTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String LEDGER = "memory/2026-06-01.md";
    private static final String MATCH = "{\"paths\":[\"" + LEDGER + "\"]}";
    @TempDir Path directory;

    @Test
    void concurrentPromptSubscriptionsRegisterOneRetrievalPerReply() {
        var entered = Sinks.<Void>empty();
        var release = new CountDownLatch(1);
        var recorder = mock(InvocationRecorder.class);
        // Hold the first registration open until the second subscription has returned.
        doAnswer(
                        invocation -> {
                            if (entered.tryEmitEmpty() == Sinks.EmitResult.OK) {
                                assertTrue(release.await(10, TimeUnit.SECONDS));
                            }
                            return null;
                        })
                .when(recorder)
                .cancelOnFinish(any());
        var rc = RuntimeContext.builder().put(InvocationRecorder.CONTEXT_KEY, recorder).build();
        var agent = mock(Agent.class);
        try (var middleware =
                new MemoryRetrievalMiddleware(
                        new WorkspaceManager(directory), MemoryConfig.defaults())) {
            var prompt = middleware.onSystemPrompt(agent, rc, "same");
            var first = prompt.subscribeOn(Schedulers.boundedElastic());
            var second =
                    entered.asMono()
                            .publishOn(Schedulers.boundedElastic())
                            .then(prompt)
                            .doFinally(signal -> release.countDown());
            middleware
                    .onAgent(
                            agent,
                            rc,
                            new AgentInput(List.of(new UserMessage("q"))),
                            ignored -> Mono.when(first, second).thenMany(Flux.empty()))
                    .blockLast(TIMEOUT);
            verify(recorder).cancelOnFinish(any());
        }
    }

    @Test
    void optInAndBounds() {
        assertFalse(MemoryConfig.defaults().retrievalEnabled());
        assertNull(MemoryConfig.defaults().retrievalModel());
        var builder = MemoryConfig.builder();
        assertThrows(IllegalArgumentException.class, () -> builder.retrievalMaxFiles(0));
        assertThrows(IllegalArgumentException.class, () -> builder.retrievalMaxSelectedFiles(0));
        assertThrows(IllegalArgumentException.class, () -> builder.retrievalMaxSelectedFiles(6));
        assertThrows(IllegalArgumentException.class, () -> builder.retrievalMaxFileChars(-1));
        assertThrows(IllegalArgumentException.class, () -> builder.retrievalMaxFileChars(0));
        assertThrows(IllegalArgumentException.class, () -> builder.retrievalMaxDescriptorChars(0));
    }

    @Test
    void boundsManifestAndExcerptsAndSelectsOnlyDistinctListedPathsInModelOrder() {
        WorkspaceManager workspace = mock(WorkspaceManager.class);
        var rc =
                RuntimeContext.builder()
                        .put(
                                Clock.class,
                                Clock.fixed(Instant.parse("2026-06-03T23:59:59Z"), ZoneOffset.UTC))
                        .build();
        new ContextConventionsMiddleware().onSystemPrompt(null, rc, "").block(TIMEOUT);
        rc.put(Clock.class, Clock.fixed(Instant.parse("2026-06-04T00:00:01Z"), ZoneOffset.UTC));
        when(workspace.listMemoryFilePaths(rc))
                .thenReturn(
                        List.of(
                                "memory/2026-05-30.md",
                                "memory/2026-02-30.md",
                                LEDGER,
                                LEDGER,
                                "memory/2026-05-31.md",
                                "memory/archive/2026-06-02.md",
                                "MEMORY.md",
                                "notes.md"));
        when(workspace.readMemoryFileUtf8(rc, "MEMORY.md")).thenReturn("abc😀secret");
        when(workspace.readMemoryFileUtf8(rc, LEDGER))
                .thenReturn("---\nname: internal\ndescription: travel plans\n---\nprivate😀xyz");
        when(workspace.readMemoryFileUtf8(rc, "memory/2026-05-31.md")).thenReturn("third");
        var config =
                MemoryConfig.builder()
                        .retrievalMaxFiles(3)
                        .retrievalMaxSelectedFiles(2)
                        .retrievalMaxDescriptorChars(6)
                        .retrievalMaxFileChars(4)
                        .build();
        var selector = mock(Model.class);
        when(selector.getModelName()).thenReturn("selector");
        when(selector.supportsNativeStructuredOutput()).thenReturn(true);
        when(selector.stream(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            List<Msg> messages = invocation.getArgument(0);
                            String payload = messages.get(1).getTextContent();
                            assertTrue(payload.contains("2026-06-03"));
                            assertTrue(payload.contains("travel"));
                            assertTrue(payload.contains("where?"));
                            assertFalse(payload.contains("plans"));
                            assertFalse(payload.contains("private"));
                            assertFalse(payload.contains("2026-05-30"));
                            assertEquals(List.of(), invocation.getArgument(1));
                            GenerateOptions options = invocation.getArgument(2);
                            var format = options.getResponseFormat().getJsonSchema();
                            assertNull(format.getStrict());
                            var schema = format.getSchema();
                            assertEquals(List.of("paths"), schema.get("required"));
                            assertEquals(false, schema.get("additionalProperties"));
                            var properties = (Map<?, ?>) schema.get("properties");
                            var paths = (Map<?, ?>) properties.get("paths");
                            assertEquals("array", paths.get("type"));
                            assertEquals("string", ((Map<?, ?>) paths.get("items")).get("type"));
                            return Flux.just(
                                    response("{\"paths\":[\"../secret\",\"memory/2026-05-30.md\","),
                                    response(
                                            "\""
                                                    + LEDGER
                                                    + "\",\""
                                                    + LEDGER
                                                    + "\",\"MEMORY.md\",\"memory/2026-05-31.md\"]}"));
                        });
        var hint =
                new MemoryRetriever(workspace, config)
                        .retrieve(rc, selector, "where?")
                        .block(TIMEOUT);
        assertNotNull(hint);
        String rendered = hint.getHint();
        assertTrue(
                rendered.contains(
                        "entry date: 2026-06-01 (Monday), today: 2026-06-03 (Wednesday)"));
        assertTrue(rendered.contains("\nxyz\n\n## Curated memory"));
        assertTrue(rendered.endsWith("\nabc"));
        verify(workspace, times(3)).readMemoryFileUtf8(any(), any());
    }

    @Test
    void descriptorUsesBodyWhenFrontmatterHasNoDescriptionAndBoundsTheQuery() {
        var rc = RuntimeContext.empty();
        var workspace = new WorkspaceManager(directory);
        workspace.writeMemoryFileUtf8(
                rc, LEDGER, "---\nname: internal\n---\n## Memory Flush — 12:00\ntravel");
        workspace.writeMemoryFileUtf8(rc, "MEMORY.md", "----\ndescription: unrelated");
        workspace.writeMemoryFileUtf8(rc, "memory/2026-05-31.md", "---\nno closing delimiter");
        workspace.writeMemoryFileUtf8(
                rc,
                "memory/2026-05-30.md",
                "## Memory Save — 2026-05-30T12:00:00Z\n- [user] prefers iced coffee");
        var selector = mock(Model.class);
        when(selector.getModelName()).thenReturn("selector");
        when(selector.stream(any(), any(), any()))
                .thenAnswer(
                        call -> {
                            List<Msg> messages = call.getArgument(0);
                            String payload = messages.get(1).getTextContent();
                            assertTrue(payload.contains("prefers iced coffee"));
                            assertFalse(payload.contains("## Memory Save"));
                            assertTrue(payload.contains("travel"));
                            assertTrue(payload.contains("----"));
                            assertTrue(payload.contains("no closing delimiter"));
                            assertTrue(payload.contains("latest request"));
                            assertFalse(payload.contains("internal"));
                            assertFalse(payload.contains("unrelated"));
                            assertFalse(payload.contains("old request"));
                            return Flux.just(response(MATCH));
                        });
        var result =
                new MemoryRetriever(workspace, MemoryConfig.defaults())
                        .retrieve(
                                rc, selector, "old request" + "a".repeat(4000) + "latest request");
        verify(selector, never()).stream(any(), any(), any());
        assertNotNull(result.block(TIMEOUT));
    }

    @ParameterizedTest
    @ValueSource(ints = {11, 4000})
    void curatedLimitAppliesOnlyToTheMissingMiddle(int limit) {
        String prefix = "already visible\n";
        String suffix = "visible tail";
        String hint =
                curatedHint(
                        new MemoryWindow(prefix.length(), suffix.length()),
                        prefix + "... truncated ..." + suffix,
                        prefix + "new details and more" + suffix + "\r\n",
                        limit);
        assertEquals(
                "## Curated memory (MEMORY.md)\n"
                        + (limit == 11 ? "new details" : "new details and more"),
                hint);
    }

    @Test
    void curatedMemorySkipsVisibleTailButKeepsChangedFactsIntact() {
        assertEquals(
                "## Curated memory (MEMORY.md)\nnew details",
                curatedHint(new MemoryWindow(0, 4), "tail", "new detailstail", 100));
        assertEquals(
                "## Curated memory (MEMORY.md)\nAppointment at 13",
                curatedHint(null, "Appointment at 12", "Appointment at 13", 100));
        assertEquals(
                "## Curated memory (MEMORY.md)\nbuy milk",
                curatedHint(null, "milk", "buy milk", 100));
    }

    private String curatedHint(MemoryWindow window, String visible, String text, int limit) {
        var rc = RuntimeContext.empty();
        rc.put(MemoryWindow.class, window);
        WorkspaceContextMaterials.register(
                rc, List.of(new ContextItem("memory", "workspace:MEMORY.md", visible)));
        var workspace = new WorkspaceManager(directory);
        workspace.writeMemoryFileUtf8(rc, "MEMORY.md", text);
        var selector = model(Flux.just(response("{\"paths\":[\"MEMORY.md\"]}")));
        var config = MemoryConfig.builder().retrievalMaxFileChars(limit).build();
        var hint =
                new MemoryRetriever(workspace, config).retrieve(rc, selector, "q").block(TIMEOUT);
        assertNotNull(hint);
        return hint.getHint();
    }

    @Test
    void ledgerDescriptorReflectsTheRetainedExcerpt() {
        var rc = RuntimeContext.empty();
        var workspace = new WorkspaceManager(directory);
        workspace.writeMemoryFileUtf8(
                rc, LEDGER, "obsolete topic\n## Memory Flush — 12:00\nnew itinerary");
        workspace.writeMemoryFileUtf8(rc, "memory/2026-05-31.md", "---\ntags: hidden\n---\ntrip");
        workspace.writeMemoryFileUtf8(
                rc, "memory/2026-05-30.md", "## Memory Flush — 2026-05-30T12:00:00Z\ncoffee");
        workspace.writeMemoryFileUtf8(
                rc, "memory/2026-05-29.md", "## Memory Save — 2026-05-29T12:00:00Z\ntea");
        workspace.writeMemoryFileUtf8(rc, "memory/2026-05-28.md", "keep partial body\nsecond");
        var config = MemoryConfig.builder().retrievalMaxFileChars(13).build();
        var selector = mock(Model.class);
        when(selector.getModelName()).thenReturn("selector");
        when(selector.stream(any(), any(), any()))
                .thenAnswer(
                        call -> {
                            List<Msg> messages = call.getArgument(0);
                            String payload = messages.get(1).getTextContent();
                            assertTrue(payload.contains("new itinerary"));
                            assertFalse(payload.contains("obsolete topic"));
                            assertTrue(payload.contains("trip"));
                            assertFalse(payload.contains("idden"));
                            assertTrue(payload.contains("coffee"));
                            assertTrue(payload.contains("tea"));
                            assertFalse(payload.contains("00Z"));
                            assertTrue(payload.contains("body"));
                            return Flux.just(response(MATCH));
                        });
        assertNotNull(
                new MemoryRetriever(workspace, config).retrieve(rc, selector, "q").block(TIMEOUT));
    }

    @Test
    void selectorOverridesMemoryAndPerCallModels() {
        var rc = RuntimeContext.empty();
        var workspace = mock(WorkspaceManager.class);
        var agent = mock(ReActAgent.class);
        var primary = model(Flux.empty());
        var memory = model(Flux.empty());
        var selector = model(Flux.empty());
        when(agent.getModel(rc)).thenReturn(primary);
        var config = MemoryConfig.builder().retrievalEnabled(true);
        try (var fallback = new MemoryRetrievalMiddleware(workspace, config.build());
                var dedicated =
                        new MemoryRetrievalMiddleware(workspace, config.model(memory).build());
                var override =
                        new MemoryRetrievalMiddleware(
                                workspace, config.retrievalModel(selector).build())) {
            assertSame(primary, fallback.model(agent, rc));
            assertSame(memory, dedicated.model(agent, rc));
            assertSame(selector, override.model(agent, rc));
        }
        assertNull(
                new MemoryRetriever(workspace, config.build())
                        .retrieve(rc, null, "q")
                        .block(TIMEOUT));
        verify(workspace, never()).listMemoryFilePaths(any());
    }

    @Test
    void cancellationDuringReadStopsBeforeTheNextFile() {
        var rc = RuntimeContext.empty();
        var workspace = mock(WorkspaceManager.class);
        var selector = mock(Model.class);
        var subscriber = new BaseSubscriber<HintBlock>() {};
        when(workspace.listMemoryFilePaths(rc)).thenReturn(List.of("MEMORY.md", LEDGER));
        when(workspace.readMemoryFileUtf8(rc, "MEMORY.md"))
                .thenAnswer(
                        call -> {
                            // A synchronous storage backend may return normally after cancellation.
                            subscriber.cancel();
                            return "late result";
                        });

        new MemoryRetriever(workspace, MemoryConfig.defaults())
                .retrieve(rc, selector, "q")
                .subscribe(subscriber);

        verify(workspace).readMemoryFileUtf8(rc, "MEMORY.md");
        verify(workspace, never()).readMemoryFileUtf8(rc, LEDGER);
        verify(selector, never()).stream(any(), any(), any());
    }

    @Test
    void skipsUnreadableFileWithoutDiscardingOtherCandidates() {
        var rc = RuntimeContext.empty();
        var workspace = mock(WorkspaceManager.class);
        when(workspace.listMemoryFilePaths(rc)).thenReturn(List.of("MEMORY.md", LEDGER));
        when(workspace.readMemoryFileUtf8(rc, "MEMORY.md")).thenThrow(new IllegalStateException());
        when(workspace.readMemoryFileUtf8(rc, LEDGER)).thenReturn("available");
        var selector = model(Flux.just(response(MATCH)));
        var config = MemoryConfig.builder().retrievalMaxFiles(1).build();
        var recall =
                new MemoryRetriever(workspace, config).retrieve(rc, selector, "q").block(TIMEOUT);
        assertTrue(recall.getHint().endsWith("available"));
    }

    @Test
    void skipsNonMemoryFilesAndInvalidDatesWithoutCallingTheModel() {
        var rc = RuntimeContext.empty();
        var workspace = mock(WorkspaceManager.class);
        var selector = mock(Model.class);
        when(workspace.listMemoryFilePaths(rc))
                .thenReturn(
                        List.of(
                                "memory/2026-02-30.md",
                                "memory/archive/2026-02-01.md",
                                "memory/notes.md"));
        assertNull(
                new MemoryRetriever(workspace, MemoryConfig.defaults())
                        .retrieve(rc, selector, "question")
                        .block(TIMEOUT));
        verify(selector, never()).stream(any(), any(), any());
        verify(workspace, never()).readMemoryFileUtf8(any(), any());
    }

    @Test
    void noRetrievalForSyntheticOrNonUserInput() {
        var workspace = mock(WorkspaceManager.class);
        var recorder = mock(InvocationRecorder.class);
        var rc = RuntimeContext.builder().put(InvocationRecorder.CONTEXT_KEY, recorder).build();
        var input =
                new AgentInput(
                        List.of(
                                Msg.builder().role(MsgRole.ASSISTANT).textContent("answer").build(),
                                Msg.builder()
                                        .role(MsgRole.USER)
                                        .textContent("internal")
                                        .metadata(Map.of(Msg.METADATA_SYNTHETIC, true))
                                        .build()));
        try (var middleware =
                new MemoryRetrievalMiddleware(
                        workspace,
                        MemoryConfig.builder()
                                .retrievalEnabled(true)
                                .retrievalModel(model(Flux.empty()))
                                .build())) {
            middleware
                    .onAgent(
                            null,
                            rc,
                            input,
                            ignored ->
                                    middleware
                                            .onSystemPrompt(null, rc, "prompt")
                                            .thenMany(Flux.empty()))
                    .blockLast(TIMEOUT);
            // Registration is synchronous even if the reply ends before the worker runs.
            verify(recorder, never()).cancelOnFinish(any());
            verify(workspace, never()).listMemoryFilePaths(any());
        }
    }

    @Test
    void concurrentSessionsOfOneUserKeepTheirOwnExcerpts() {
        var namespaces = IsolationScope.SESSION.toNamespaceFactory();
        var fs =
                new RemoteFilesystemSpec(new InMemoryStore())
                        .isolationScope(IsolationScope.SESSION)
                        .toFilesystem(directory, "test", namespaces);
        var workspace = new WorkspaceManager(directory, fs, null, namespaces);
        var agent = mock(Agent.class);
        var calls = new AtomicInteger();
        Model selector = mock(Model.class);
        when(selector.getModelName()).thenReturn("selector");
        when(selector.stream(any(), any(), any()))
                .thenAnswer(
                        invocation ->
                                Flux.deferContextual(
                                        view -> {
                                            calls.incrementAndGet();
                                            var ready = view.<Sinks.Empty<Void>>get("ready");
                                            return Flux.just(response(MATCH))
                                                    .doFinally(signal -> ready.tryEmitEmpty());
                                        }));
        var config = MemoryConfig.builder().retrievalEnabled(true).retrievalModel(selector).build();
        try (var middleware = new MemoryRetrievalMiddleware(workspace, config)) {
            int count = 128;
            var completed =
                    Flux.range(0, count)
                            .flatMap(
                                    n -> {
                                        var rc =
                                                RuntimeContext.builder()
                                                        .userId("shared")
                                                        .sessionId("s" + n)
                                                        .build();
                                        String fact = "session-" + n + "-only";
                                        workspace.writeMemoryFileUtf8(rc, LEDGER, fact);
                                        var ready = Sinks.<Void>empty();
                                        return project(middleware, agent, rc, ready.asMono())
                                                .contextWrite(ctx -> ctx.put("ready", ready))
                                                .doOnNext(text -> assertSessionFact(text, fact));
                                    },
                                    16)
                            .count()
                            .block(TIMEOUT);
            assertEquals((long) count, completed);
            assertEquals(count, calls.get());
        }
    }

    private static void assertSessionFact(String text, String expected) {
        var facts = text.lines().filter(line -> line.startsWith("session-")).toList();
        assertEquals(List.of(expected), facts);
    }

    @Test
    void selectionCapsFiveDistinctExcerptsAfterFiltering() {
        var rc = RuntimeContext.empty();
        var workspace = new WorkspaceManager(directory);
        var paths = new ArrayList<String>();
        for (int i = 1; i <= 8; i++) {
            var path = "memory/2026-05-0" + i + ".md";
            workspace.writeMemoryFileUtf8(rc, path, "x".repeat(8192) + "😀" + i);
            paths.add(path);
        }
        paths.add(0, paths.get(0));
        paths.add(0, "memory/2026-02-30.md");
        var json = JsonUtils.getJsonCodec().toJson(Map.of("paths", paths));
        var selector = model(Flux.just(response(json)));
        var config =
                MemoryConfig.builder()
                        .retrievalMaxSelectedFiles(5)
                        .retrievalMaxFileChars(3)
                        .build();
        var hint =
                new MemoryRetriever(workspace, config)
                        .retrieve(rc, selector, "question")
                        .block(TIMEOUT);
        assertEquals(
                List.of("😀1", "😀2", "😀3", "😀4", "😀5"),
                hint.getHint()
                        .lines()
                        .filter(line -> !line.isBlank() && !line.startsWith("##"))
                        .toList());
    }

    @Test
    void lateResultFromCancelledReplyCannotReachNextReply() throws InterruptedException {
        var agent = mock(Agent.class);
        var rc = RuntimeContext.builder().userId("same").sessionId("same").build();
        var workspace = new WorkspaceManager(directory);
        workspace.writeMemoryFileUtf8(rc, LEDGER, "previous");
        var started = new CountDownLatch(1);
        var old = Sinks.<ChatResponse>one();
        var ready = Sinks.<Void>empty();
        var calls = new AtomicInteger();
        var selector =
                model(
                        Flux.defer(
                                () ->
                                        calls.incrementAndGet() == 1
                                                ? old.asMono()
                                                        .flux()
                                                        .doOnSubscribe(s -> started.countDown())
                                                : Flux.just(response(MATCH))
                                                        .doFinally(
                                                                signal -> ready.tryEmitEmpty())));
        var config = MemoryConfig.builder().retrievalEnabled(true).retrievalModel(selector).build();
        try (var middleware = new MemoryRetrievalMiddleware(workspace, config)) {
            var first = project(middleware, agent, rc, Mono.never()).subscribe();
            try {
                assertTrue(started.await(10, TimeUnit.SECONDS));
            } finally {
                first.dispose();
            }
            workspace.writeMemoryFileUtf8(rc, LEDGER, "current");
            var result =
                    project(
                                    middleware,
                                    agent,
                                    rc,
                                    ready.asMono()
                                            .then(
                                                    Mono.fromRunnable(
                                                            () ->
                                                                    old.tryEmitValue(
                                                                            response(MATCH)))))
                            .block(TIMEOUT);
            assertTrue(result.contains("current"));
            assertFalse(result.contains("previous"));
            middleware.close();
            var input = new AgentInput(List.of(new UserMessage("again")));
            middleware
                    .onAgent(
                            agent,
                            rc,
                            input,
                            ignored ->
                                    middleware
                                            .onSystemPrompt(agent, rc, "prompt")
                                            .thenMany(Flux.empty()))
                    .blockLast(TIMEOUT);
            assertEquals(2, calls.get());
        }
    }

    @Test
    void scopesConcurrentReadsByWorkspaceIdentity() {
        var namespaces = IsolationScope.USER.toNamespaceFactory();
        var fs =
                new RemoteFilesystemSpec(new InMemoryStore())
                        .isolationScope(IsolationScope.USER)
                        .toFilesystem(directory, "test", namespaces);
        var workspace = new WorkspaceManager(directory, fs, null, namespaces);
        var alice = RuntimeContext.builder().userId("alice").sessionId("shared").build();
        var bob = RuntimeContext.builder().userId("bob").sessionId("shared").build();
        workspace.writeMemoryFileUtf8(alice, LEDGER, "alice-only");
        workspace.writeMemoryFileUtf8(bob, LEDGER, "bob-only");
        // Neither reply can reason until both selectors have finished.
        var remaining = new AtomicInteger(2);
        var both = Sinks.<Void>empty();
        var selector =
                model(
                        Flux.just(response(MATCH))
                                .doFinally(
                                        signal -> {
                                            if (remaining.decrementAndGet() == 0)
                                                both.tryEmitEmpty();
                                        }));
        var config = MemoryConfig.builder().retrievalEnabled(true).retrievalModel(selector).build();
        var agent = mock(Agent.class);
        try (var middleware = new MemoryRetrievalMiddleware(workspace, config)) {
            var results =
                    Mono.zip(
                                    project(middleware, agent, alice, both.asMono()),
                                    project(middleware, agent, bob, both.asMono()))
                            .block(TIMEOUT);
            assertTrue(results.getT1().contains("alice-only"));
            assertFalse(results.getT1().contains("bob-only"));
            assertTrue(results.getT2().contains("bob-only"));
            assertFalse(results.getT2().contains("alice-only"));
        }
    }

    private static Mono<String> project(
            MemoryRetrievalMiddleware middleware,
            Agent agent,
            RuntimeContext rc,
            Mono<Void> ready) {
        var builder = new HarnessContextBuilder(ContextPolicy.defaults(), null, null);
        var input =
                new ModelCallInput(
                        List.of(new UserMessage("question")), List.of(), null, model(Flux.empty()));
        var request = builder.prepare(agent, rc, input, "first", Purpose.REASONING);
        var step =
                middleware
                        .onSystemPrompt(agent, rc, "prompt")
                        .then(ready)
                        .then(request)
                        .map(prepared -> new AgentResultEvent(prepared.messages().get(1)));
        return middleware
                .onAgent(
                        agent,
                        rc,
                        new AgentInput(input.messages()),
                        ignored -> step.cast(AgentEvent.class).flux())
                .ofType(AgentResultEvent.class)
                .single()
                .map(event -> event.getResult().getTextContent());
    }

    @Test
    void readyHintIsProjectedOnceOnlyForReasoningAndNeverPersisted() {
        var started = Sinks.<Void>empty();
        var selected = Sinks.<Void>empty();
        var output = Sinks.<ChatResponse>one();
        Model selector =
                model(
                        output.asMono()
                                .flux()
                                .doOnSubscribe(s -> started.tryEmitEmpty())
                                .doFinally(signal -> selected.tryEmitEmpty()));
        var agent = mock(Agent.class);
        var rc = RuntimeContext.builder().agentState(AgentState.builder().build()).build();
        var workspace = new WorkspaceManager(directory);
        workspace.writeMemoryFileUtf8(rc, LEDGER, "recall-only");
        var config = MemoryConfig.builder().retrievalEnabled(true).retrievalModel(selector).build();
        var builder = new HarnessContextBuilder(ContextPolicy.defaults(), null, null);
        var input =
                new ModelCallInput(List.of(new UserMessage("question")), List.of(), null, selector);
        var steps =
                builder.prepare(agent, rc, input, "first", Purpose.REASONING)
                        .doOnNext(
                                request -> {
                                    assertEquals(1, request.messages().size());
                                    assertEquals(
                                            Sinks.EmitResult.OK,
                                            output.tryEmitValue(response(MATCH)));
                                })
                        .then(selected.asMono())
                        .then(builder.prepare(agent, rc, input, "summary", Purpose.SUMMARY))
                        .doOnNext(request -> assertEquals(1, request.messages().size()))
                        .then(builder.prepare(agent, rc, input, "second", Purpose.REASONING))
                        .doOnNext(
                                request -> {
                                    assertEquals(2, request.messages().size());
                                    var hint = request.messages().get(1);
                                    assertTrue(hint.getTextContent().contains("recall-only"));
                                    assertEquals(
                                            true, hint.getMetadata().get(Msg.METADATA_SYNTHETIC));
                                })
                        .then(builder.prepare(agent, rc, input, "third", Purpose.REASONING))
                        .doOnNext(request -> assertEquals(1, request.messages().size()));
        try (var middleware = new MemoryRetrievalMiddleware(workspace, config)) {
            middleware
                    .onAgent(
                            agent,
                            rc,
                            new AgentInput(input.messages()),
                            ignored ->
                                    middleware
                                            .onSystemPrompt(agent, rc, "unchanged")
                                            .then(started.asMono())
                                            .then(steps)
                                            .thenMany(Flux.empty()))
                    .blockLast(TIMEOUT);
            assertTrue(rc.getAgentState().contextMutable().isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"cancel", "close", "closeFailure", "complete", "error"})
    void stopsInFlightSelectionOnEveryExit(String exit) throws Exception {
        var started = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        Model selector =
                model(
                        Flux.<ChatResponse>create(
                                sink -> {
                                    sink.onCancel(
                                            () -> {
                                                cancelled.countDown();
                                                if ("closeFailure".equals(exit))
                                                    throw new IllegalStateException(
                                                            "provider cleanup");
                                            });
                                    started.countDown();
                                }));
        var end = Sinks.<AgentEvent>one();
        var rc = RuntimeContext.empty();
        var workspace = new WorkspaceManager(directory);
        workspace.writeMemoryFileUtf8(rc, LEDGER, "test");
        try (var middleware =
                new MemoryRetrievalMiddleware(
                        workspace,
                        MemoryConfig.builder()
                                .retrievalEnabled(true)
                                .retrievalModel(selector)
                                .build())) {
            var error = new AtomicReference<Throwable>();
            var cancelledAtExit = new AtomicReference<Boolean>();
            var reply =
                    middleware
                            .onAgent(
                                    null,
                                    rc,
                                    new AgentInput(List.of(new UserMessage("q"))),
                                    input ->
                                            middleware
                                                    .onSystemPrompt(null, rc, "prompt")
                                                    .thenMany(end.asMono()))
                            .doOnTerminate(() -> cancelledAtExit.set(cancelled.getCount() == 0))
                            .subscribe(ignored -> {}, error::set);
            try {
                assertTrue(started.await(10, TimeUnit.SECONDS));
                switch (exit) {
                    case "cancel" -> reply.dispose();
                    case "close", "closeFailure" -> middleware.close();
                    case "complete" -> end.tryEmitEmpty();
                    case "error" -> end.tryEmitError(new IllegalStateException("main"));
                }
                assertTrue(cancelled.await(10, TimeUnit.SECONDS));
                if ("complete".equals(exit) || "error".equals(exit))
                    assertEquals(true, cancelledAtExit.get());
                if ("error".equals(exit)) assertEquals("main", error.get().getMessage());
                else assertNull(error.get());
            } finally {
                reply.dispose();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({
        "complete,true",
        "error,true",
        "cancel,true",
        "complete,false",
        "error,false",
        "cancel,false"
    })
    void journalRecordsCancellationBeforeTheReplyEnds(String exit, boolean observed) {
        var started = Sinks.<Void>empty();
        var late = Sinks.<ChatResponse>one();
        var selector =
                model(late.asMono().flux().doOnSubscribe(s -> started.tryEmitEmpty()), observed);
        // A result arriving during finalization can no longer serve a reasoning request.
        var atFinish =
                new MiddlewareBase() {
                    @Override
                    public Mono<Void> onAgentFinish(
                            Agent agent, RuntimeContext context, Msg result) {
                        late.tryEmitValue(response(MATCH));
                        return Mono.empty();
                    }
                };
        var failure = new IllegalStateException("primary failed");
        Flux<ChatResponse> result =
                switch (exit) {
                    case "cancel" -> Flux.never();
                    case "error" -> Flux.error(failure);
                    default -> Flux.just(response("done"));
                };
        var primary = model(started.asMono().thenMany(result));
        var config =
                MemoryConfig.builder()
                        .retrievalEnabled(true)
                        .retrievalModel(selector)
                        .model(model(Flux.empty()))
                        .flushTrigger(MemoryConfig.FlushTrigger.never())
                        .build();
        var rc = RuntimeContext.builder().userId("alice").sessionId("journal").build();
        var policy = mock(ModelCallPolicy.class);
        when(policy.hasAfterCall()).thenReturn(true);
        rc.put(ModelCallPolicy.CONTEXT_KEY, policy);
        try (var agent =
                testAgent()
                        .model(primary)
                        .memory(config)
                        .middleware(atFinish)
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .build()) {
            agent.getWorkspaceManager().writeMemoryFileUtf8(rc, LEDGER, "entry");
            var reply = agent.call("question", rc);
            if (exit.equals("cancel")) {
                var subscription = reply.subscribe();
                try {
                    started.asMono().block(TIMEOUT);
                } finally {
                    subscription.dispose();
                }
            } else if (exit.equals("error")) {
                assertSame(
                        failure,
                        assertThrows(IllegalStateException.class, () -> reply.block(TIMEOUT)));
            } else {
                assertEquals("done", reply.block(TIMEOUT).getTextContent());
            }
            // Subscriber cancellation returns before the journal commit completes.
            var journal = agent.threadJournal(rc);
            var events =
                    Flux.interval(Duration.ZERO, Duration.ofMillis(10))
                            .map(tick -> journal.readAfter(0, 1000))
                            .filter(
                                    batch ->
                                            batch.stream()
                                                    .anyMatch(e -> "run/end".equals(e.type())))
                            .next()
                            .block(TIMEOUT);
            var cancelled =
                    events.stream()
                            .filter(event -> "model/end".equals(event.type()))
                            .filter(event -> "MEMORY_RETRIEVAL".equals(event.data().get("purpose")))
                            .filter(event -> "cancelled".equals(event.data().get("status")))
                            .findFirst()
                            .orElseThrow();
            verify(policy, timeout(5000))
                    .afterCall(
                            eq((String) cancelled.data().get("modelCallId")),
                            any(),
                            eq("cancelled"),
                            any(),
                            any());
            long finished =
                    events.stream()
                            .filter(event -> "run/end".equals(event.type()))
                            .findFirst()
                            .orElseThrow()
                            .seq();
            assertTrue(cancelled.seq() < finished);
            if (observed) {
                var request =
                        events.stream()
                                .filter(event -> "model/request_ended".equals(event.type()))
                                .filter(
                                        event ->
                                                cancelled
                                                        .data()
                                                        .get("modelCallId")
                                                        .equals(event.data().get("modelCallId")))
                                .findFirst()
                                .orElseThrow();
                assertEquals("cancelled", request.data().get("status"));
                assertTrue(request.seq() < cancelled.seq());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"default", "hooks", "tools", "workspace", "enabled"})
    void builderRespectsOptOuts(String mode) {
        var builder =
                testAgent()
                        .model(model(Flux.empty()))
                        .memory(
                                MemoryConfig.builder()
                                        .retrievalEnabled(!mode.equals("default"))
                                        .build());
        if (mode.equals("hooks")) builder.disableMemoryHooks();
        if (mode.equals("tools")) builder.disableMemoryTools();
        if (mode.equals("workspace")) builder.disableWorkspaceContext();
        try (var agent = builder.build()) {
            assertEquals(
                    mode.equals("enabled"),
                    agent.getDelegate().getMiddlewares().stream()
                            .anyMatch(MemoryRetrievalMiddleware.class::isInstance));
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "match",
                "overlap",
                "fenced",
                "inlineFence",
                "prose",
                "budget",
                "customBudget",
                "invalid",
                "failure",
                "timeout",
                "io",
                "empty",
                "nullPaths",
                "extra",
                "duplicatePaths",
                "nullEntry",
                "trailing",
                "incomplete",
                "mixed"
            })
    void realReplyProjectsOnlyUsableSelections(String mode) {
        var completed = Sinks.<Void>empty();
        Flux<ChatResponse> result =
                switch (mode) {
                    case "match", "budget", "customBudget" -> Flux.just(response(MATCH));
                    case "fenced" -> Flux.just(response("```json\n" + MATCH + "\n```"));
                    case "inlineFence" -> Flux.just(response("```json " + MATCH + " ```"));
                    case "prose" -> Flux.just(response("Explanation: " + MATCH));
                    case "overlap" ->
                            Flux.just(response("{\"paths\":[\"MEMORY.md\",\"" + LEDGER + "\"]}"));
                    case "extra" -> Flux.just(response("{\"extra\":true," + MATCH.substring(1)));
                    case "duplicatePaths" ->
                            Flux.just(response("{\"paths\":[]," + MATCH.substring(1)));
                    case "nullEntry" -> Flux.just(response(MATCH.replace("[", "[null,")));
                    case "trailing" -> Flux.just(response(MATCH + " {}"));
                    case "nullPaths" -> Flux.just(response("{\"paths\":null}"));
                    case "incomplete" ->
                            Flux.just(
                                    response(MATCH),
                                    ChatResponse.builder().finishReason("incomplete").build());
                    case "mixed" ->
                            Flux.just(
                                    response(MATCH),
                                    ChatResponse.builder()
                                            .content(
                                                    List.of(
                                                            ToolUseBlock.builder()
                                                                    .id("unexpected")
                                                                    .name("ignored")
                                                                    .input(Map.of())
                                                                    .build()))
                                            .build());
                    case "invalid" -> Flux.just(response("not JSON"));
                    case "timeout" -> Flux.error(new TimeoutException());
                    case "io" -> Flux.error(new IOException());
                    case "failure" -> Flux.error(new IllegalStateException("selector unavailable"));
                    default -> Flux.just(response("{\"paths\":[]}"));
                };
        Model selector = model(result.doFinally(signal -> completed.tryEmitEmpty()));
        var config =
                MemoryConfig.builder()
                        .retrievalEnabled(true)
                        .retrievalModel(selector)
                        .retrievalMaxFiles(1)
                        .retrievalMaxSelectedFiles(1)
                        .model(model(Flux.empty()))
                        .flushTrigger(MemoryConfig.FlushTrigger.never())
                        .build();
        var seen = new AtomicReference<List<Msg>>();
        Model primary = mock(Model.class);
        when(primary.getModelName()).thenReturn("primary");
        when(primary.stream(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            seen.set(invocation.getArgument(0));
                            return Flux.just(response("done"));
                        });
        // Hold just the test's reasoning boundary until the fake selector has terminated.
        var gate =
                new MiddlewareBase() {
                    @Override
                    public Flux<AgentEvent> onReasoning(
                            Agent agent,
                            RuntimeContext rc,
                            ReasoningInput input,
                            Function<ReasoningInput, Flux<AgentEvent>> next) {
                        return completed.asMono().thenMany(Flux.defer(() -> next.apply(input)));
                    }
                };
        var rc =
                RuntimeContext.builder()
                        .userId("user")
                        .sessionId("test")
                        .put(
                                Clock.class,
                                Clock.fixed(Instant.parse("2032-02-29T12:00:00Z"), ZoneOffset.UTC))
                        .build();
        ContextTokenEstimator estimator =
                input ->
                        new ContextTokenEstimator.Estimate(
                                input.messages().stream()
                                                .anyMatch(
                                                        msg ->
                                                                msg.getTextContent()
                                                                        .contains("only-in-ledger"))
                                        ? 101
                                        : 1,
                                "fixture",
                                true);
        var builder = testAgent().model(primary).memory(config).middleware(gate);
        boolean customBudget = mode.equals("customBudget");
        if (customBudget) {
            builder.contextSelectionPolicy(items -> List.of("workspace:MEMORY.md"));
        }
        try (var agent =
                builder.contextPolicy(
                                mode.equals("budget") || customBudget
                                        ? new ContextPolicy(100, 0, 0, estimator, ignored -> {})
                                        : ContextPolicy.defaults())
                        .journalEnabled(false)
                        .disableCompaction()
                        .build()) {
            if (mode.equals("overlap") || customBudget) {
                agent.getWorkspaceManager().writeMemoryFileUtf8(rc, "MEMORY.md", "curated-fact");
            }
            agent.getWorkspaceManager().writeMemoryFileUtf8(rc, LEDGER, "only-in-ledger");
            var answer = agent.call("question", rc).block(TIMEOUT);
            assertEquals("done", answer.getTextContent());
            assertEquals(
                    List.of("match", "overlap", "fenced", "inlineFence").contains(mode),
                    seen.get().stream()
                            .anyMatch(msg -> msg.getTextContent().contains("only-in-ledger")));
            if (mode.equals("match")) {
                assertTrue(
                        seen.get().stream()
                                .anyMatch(
                                        msg ->
                                                msg.getRole() == MsgRole.SYSTEM
                                                        && msg.getTextContent().contains("2032")));
                assertTrue(
                        seen.get().stream()
                                .anyMatch(
                                        msg -> msg.getTextContent().contains("today: 2032-02-29")));
            }
            if (mode.equals("overlap") || customBudget) {
                String text =
                        seen.get().stream().map(Msg::getTextContent).collect(Collectors.joining());
                assertTrue(text.contains("curated-fact"));
                assertEquals(text.indexOf("curated-fact"), text.lastIndexOf("curated-fact"));
            }
            assertFalse(
                    agent.getDelegate().getAgentState(rc).contextMutable().stream()
                            .anyMatch(msg -> msg.getTextContent().contains("only-in-ledger")));
        }
    }

    private HarnessAgent.Builder testAgent() {
        return HarnessAgent.builder()
                .name("test")
                .workspace(directory)
                .stateStore(new InMemoryAgentStateStore());
    }

    private static Model model(Flux<ChatResponse> stream) {
        return model(stream, false);
    }

    private static Model model(Flux<ChatResponse> stream, boolean observed) {
        return new Model() {
            public boolean observesProviderAttempts() {
                return observed;
            }

            public String getModelName() {
                return "fixture";
            }

            public Flux<ChatResponse> stream(
                    List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                return observed
                        ? ModelUtils.applyTimeoutAndRetry(
                                stream, options, options, "fixture", "test")
                        : stream;
            }
        };
    }

    private static ChatResponse response(String text) {
        return ChatResponse.builder()
                .content(List.of(TextBlock.builder().text(text).build()))
                .build();
    }
}
