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
package io.agentscope.core.shutdown;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.test.MockModel;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.core.hook.PreCallEvent;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.journal.ThreadCheckpoints;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.rag.GenericRAGHook;
import io.agentscope.core.rag.Knowledge;
import io.agentscope.core.rag.model.Document;
import io.agentscope.core.rag.model.DocumentMetadata;
import io.agentscope.core.rag.model.RetrieveConfig;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.state.JsonFileAgentStateStore;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.Toolkit;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

class ShutdownCaptureProbeTest {
    @ParameterizedTest(name = "{0}")
    @CsvSource({
        "new input, false, none, false, false",
        "same batch, true, none, false, false",
        "binary metadata in call, true, binary, false, false",
        "binary metadata in stream, true, binary, false, true",
        "integer metadata in call, true, integer, false, false",
        "integer metadata in stream, true, integer, false, true",
        "same normalized output, true, normalize, false, false",
        "same hook addition, true, stable-append, false, false",
        "rebuilt identical hook addition, true, rebuild-append, false, false",
        "fresh hook addition in call, true, append, false, false",
        "fresh hook addition in stream, true, append, false, true",
        "changed hook replacement, true, replace, false, false",
        "shutdown after binding new input, true, structured-stop, true, false",
        "retry after a second stop, true, none, true, false",
        "new input after a second stop, false, none, true, false"
    })
    void timedShutdownRecordsIdentityAndRestoredCallDoesNotDropNewInput(
            String scenario,
            boolean same,
            String hookMode,
            boolean interruptRecovery,
            boolean stream,
            @TempDir Path dir)
            throws Exception {
        var mgr = GracefulShutdownManager.getInstance();
        mgr.resetForTesting();
        mgr.setConfig(
                new GracefulShutdownConfig(Duration.ofMillis(100), PartialReasoningPolicy.SAVE));
        var reached = new CompletableFuture<Void>();
        var persisted = new CompletableFuture<byte[]>();
        var mapper = new ObjectMapper().findAndRegisterModules();
        var first =
                new MockModel("unused") {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> msgs, List<ToolSchema> tools, GenerateOptions opts) {
                        return Flux.defer(
                                () -> {
                                    reached.complete(null);
                                    return Flux.never();
                                });
                    }
                };
        var runtime =
                RuntimeContext.builder().userId("local-owner").sessionId("local-session").build();
        var sequence = new AtomicInteger();
        Hook enrichment =
                new Hook() {
                    @Override
                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                        if (!(event instanceof PreCallEvent preCall)) return Mono.just(event);
                        if ("normalize".equals(hookMode)
                                || ("replace".equals(hookMode) && sequence.incrementAndGet() > 1)) {
                            var messages = preCall.getInputMessages();
                            messages.set(
                                    messages.size() - 1, input("request-first", "TRANSFORMED"));
                        }
                        if ("append".equals(hookMode)
                                || "stable-append".equals(hookMode)
                                || "rebuild-append".equals(hookMode)) {
                            int revision = sequence.incrementAndGet();
                            preCall.getInputMessages()
                                    .add(
                                            Msg.builder()
                                                    .id(
                                                            "stable-append".equals(hookMode)
                                                                    ? "stable-context"
                                                                    : "context-" + revision)
                                                    .role(MsgRole.ASSISTANT)
                                                    .content(
                                                            TextBlock.builder()
                                                                    .text(
                                                                            "append"
                                                                                            .equals(
                                                                                                    hookMode)
                                                                                    ? "CONTEXT "
                                                                                            + revision
                                                                                    : "CONTEXT")
                                                                    .build())
                                                    .build());
                        }
                        return Mono.just(event);
                    }
                };
        var old = ReActAgent.builder().name("probe").hook(enrichment).model(first).build();
        mgr.bindStateSaver(
                old,
                state -> {
                    try {
                        persisted.complete(mapper.writeValueAsBytes(state));
                    } catch (Exception err) {
                        persisted.completeExceptionally(err);
                    }
                });
        var task =
                old.call(List.of(input("request-first", "FIRST", hookMode)), runtime)
                        .subscribe(x -> {}, x -> {});
        try {
            reached.get(6, TimeUnit.SECONDS);
            assertTrue(mgr.performGracefulShutdown());
            var snapshot = mapper.readValue(persisted.get(6, TimeUnit.SECONDS), AgentState.class);
            assertTrue(snapshot.isShutdownInterrupted());
            assertFalse(mapper.readTree(snapshot.toJson()).has("shutdown_applied_input_messages"));
            assertEquals(
                    List.of("normalize".equals(hookMode) ? "TRANSFORMED" : "FIRST"),
                    snapshot.getContext().stream()
                            .filter(x -> x.getRole() == MsgRole.USER)
                            .map(Msg::getTextContent)
                            .toList());
            task.dispose();
            mgr.resetForTesting();
            var store = new JsonFileAgentStateStore(dir);
            store.save("local-owner", "local-session", "agent_state", snapshot);
            if (interruptRecovery) {
                mgr.setConfig(
                        new GracefulShutdownConfig(
                                Duration.ofMillis(100), PartialReasoningPolicy.SAVE));
                var hookReached = new CompletableFuture<Void>();
                var secondSave = new CompletableFuture<byte[]>();
                boolean afterBinding = "structured-stop".equals(hookMode);
                var releaseCapability = new CompletableFuture<Void>();
                var pausedModel =
                        new MockModel("unused") {
                            @Override
                            public boolean supportsNativeStructuredOutput() {
                                hookReached.complete(null);
                                releaseCapability.orTimeout(15, TimeUnit.SECONDS).join();
                                return true;
                            }
                        };
                Hook blockingHook =
                        new Hook() {
                            @Override
                            public <T extends HookEvent> Mono<T> onEvent(T event) {
                                if (!(event instanceof PreCallEvent)) return Mono.just(event);
                                return Mono.defer(
                                        () -> {
                                            hookReached.complete(null);
                                            return Mono.never();
                                        });
                            }
                        };
                try (var second =
                        ReActAgent.builder()
                                .name("probe")
                                .stateStore(store)
                                .hook(afterBinding ? enrichment : blockingHook)
                                .model(afterBinding ? pausedModel : new MockModel("unused"))
                                .build()) {
                    mgr.bindStateSaver(
                            second,
                            state -> {
                                try {
                                    secondSave.complete(mapper.writeValueAsBytes(state));
                                } catch (Exception err) {
                                    secondSave.completeExceptionally(err);
                                }
                            });
                    RuntimeContext retryContext =
                            RuntimeContext.builder()
                                    .userId("local-owner")
                                    .sessionId("local-session")
                                    .build();
                    var retry =
                            (afterBinding
                                            ? second.call(
                                                    List.of(input("request-second", "SECOND")),
                                                    RetryProbeOutput.class,
                                                    retryContext)
                                            : second.call(
                                                    List.of(input("request-first", "FIRST")),
                                                    retryContext))
                                    .subscribeOn(Schedulers.boundedElastic())
                                    .subscribe(x -> {}, x -> {});
                    try {
                        hookReached.get(6, TimeUnit.SECONDS);
                        assertTrue(mgr.performGracefulShutdown());
                        snapshot =
                                mapper.readValue(
                                        secondSave.get(6, TimeUnit.SECONDS), AgentState.class);
                    } finally {
                        retry.dispose();
                        releaseCapability.complete(null);
                    }
                }
                mgr.resetForTesting();
                store.save("local-owner", "local-session", "agent_state", snapshot);
            }
            var next = new MockModel("OK");
            try (var replacement =
                    ReActAgent.builder()
                            .name("probe")
                            .stateStore(store)
                            .hook(enrichment)
                            .model(next)
                            .build()) {
                var restored =
                        RuntimeContext.builder()
                                .userId("local-owner")
                                .sessionId("local-session")
                                .build();
                var message =
                        same
                                ? input("request-first", "FIRST", hookMode)
                                : input("request-second", "SECOND");
                if (stream) {
                    assertNotNull(
                            replacement
                                    .streamEvents(List.of(message), restored)
                                    .collectList()
                                    .block(Duration.ofSeconds(6)));
                } else {
                    assertNotNull(
                            replacement
                                    .call(List.of(message), restored)
                                    .block(Duration.ofSeconds(6)));
                }
                var seen =
                        next.getLastMessages().stream()
                                .filter(x -> x.getRole() == MsgRole.USER)
                                .map(Msg::getTextContent)
                                .toList();
                var expected =
                        "replace".equals(hookMode)
                                ? List.of("FIRST", "TRANSFORMED")
                                : "normalize".equals(hookMode)
                                        ? List.of("TRANSFORMED")
                                        : same ? List.of("FIRST") : List.of("FIRST", "SECOND");
                assertEquals(expected, seen, scenario);
                if ("stable-append".equals(hookMode)) {
                    assertEquals(
                            1,
                            next.getLastMessages().stream()
                                    .filter(m -> "stable-context".equals(m.getId()))
                                    .count(),
                            scenario);
                }
                if ("append".equals(hookMode)) {
                    assertTrue(
                            next.getLastMessages().stream()
                                    .anyMatch(m -> "context-2".equals(m.getId())));
                }
                if ("rebuild-append".equals(hookMode)) {
                    assertEquals(
                            List.of("context-1"),
                            next.getLastMessages().stream()
                                    .map(Msg::getId)
                                    .filter(id -> id.startsWith("context-"))
                                    .toList());
                }
            }
            assertEquals(List.of("request-first"), snapshot.getShutdownInputMessageIds());
        } finally {
            task.dispose();
            old.close();
            mgr.resetForTesting();
        }
    }

    @ParameterizedTest(name = "pending recovery, fresh hook context is {0}, stream is {1}")
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void persistedHookContextDoesNotBlockPendingToolRecovery(
            boolean fresh, boolean stream, @TempDir Path dir) {
        var callInput = input("request", "REQUEST");
        var enrichment =
                Msg.builder()
                        .id("enrichment")
                        .role(MsgRole.ASSISTANT)
                        .content(TextBlock.builder().text("CONTEXT").build())
                        .build();
        var freshContext = input("new-enrichment", "NEW CONTEXT");
        var pending =
                Msg.builder()
                        .id("pending")
                        .name("probe")
                        .role(MsgRole.ASSISTANT)
                        .content(ToolUseBlock.builder().id("probe-call").name("probe").build())
                        .build();
        var store = new JsonFileAgentStateStore(dir);
        var snapshot =
                AgentState.builder()
                        .userId("owner")
                        .sessionId("pending-session")
                        .context(List.of(callInput, enrichment, pending))
                        .shutdownInterrupted(true)
                        .shutdownInputMessageIds(List.of("request"))
                        .shutdownAppliedInputs(
                                List.of(
                                        new AgentState.AppliedInputRef(0, callInput.getId(), null),
                                        new AgentState.AppliedInputRef(
                                                1, enrichment.getId(), null)))
                        .build();
        store.save("owner", "pending-session", "agent_state", snapshot);
        Hook hook =
                new Hook() {
                    @Override
                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                        if (event instanceof PreCallEvent preCall) {
                            preCall.getInputMessages().add(fresh ? freshContext : enrichment);
                        }
                        return Mono.just(event);
                    }
                };
        Toolkit toolkit = new Toolkit();
        ProbeTool probe = new ProbeTool();
        toolkit.registerTool(probe);
        var runtime = RuntimeContext.builder().userId("owner").sessionId("pending-session").build();
        var model = new MockModel("OK");
        try (var agent =
                ReActAgent.builder()
                        .name("probe")
                        .stateStore(store)
                        .model(model)
                        .hook(hook)
                        .toolkit(toolkit)
                        .build()) {
            var retry = List.of(input("request", "REQUEST"));
            assertNotNull(
                    stream
                            ? agent.streamEvents(retry, runtime)
                                    .collectList()
                                    .block(Duration.ofSeconds(6))
                            : agent.call(retry, runtime).block(Duration.ofSeconds(6)));
            assertEquals(1, probe.calls.get());
            var restored =
                    store.get("owner", "pending-session", "agent_state", AgentState.class)
                            .orElseThrow();
            assertFalse(restored.isShutdownInterrupted());
            assertNull(restored.getShutdownInputMessageIds());
            assertEquals(fresh, model.getLastMessages().stream().anyMatch(freshContext::equals));
            assertEquals(
                    1,
                    agent.getAgentState(runtime).getContext().stream()
                            .filter(msg -> "enrichment".equals(msg.getId()))
                            .count());
        }
    }

    private enum Caller {
        EXACT,
        EMPTY,
        NEW,
        REPLACED
    }

    private enum Enrichment {
        FRESH,
        APPLIED,
        CHANGED,
        UNTRACKED
    }

    private record ImageRecovery(Caller caller, boolean pendingTool, Enrichment enrichment) {}

    private static Stream<Arguments> imageRecoveryScenarios() {
        return Stream.of(
                        new ImageRecovery(Caller.EXACT, true, Enrichment.FRESH),
                        new ImageRecovery(Caller.EMPTY, true, Enrichment.FRESH),
                        new ImageRecovery(Caller.EXACT, true, Enrichment.APPLIED),
                        new ImageRecovery(Caller.EXACT, true, Enrichment.CHANGED),
                        new ImageRecovery(Caller.EXACT, true, Enrichment.UNTRACKED),
                        new ImageRecovery(Caller.EMPTY, true, Enrichment.APPLIED),
                        new ImageRecovery(Caller.EMPTY, false, Enrichment.APPLIED),
                        new ImageRecovery(Caller.EXACT, false, Enrichment.APPLIED),
                        new ImageRecovery(Caller.EMPTY, true, Enrichment.CHANGED),
                        new ImageRecovery(Caller.EMPTY, true, Enrichment.UNTRACKED),
                        new ImageRecovery(Caller.EXACT, false, Enrichment.CHANGED),
                        new ImageRecovery(Caller.EXACT, false, Enrichment.UNTRACKED),
                        new ImageRecovery(Caller.NEW, false, Enrichment.APPLIED),
                        new ImageRecovery(Caller.NEW, true, Enrichment.FRESH),
                        new ImageRecovery(Caller.REPLACED, true, Enrichment.FRESH),
                        new ImageRecovery(Caller.EMPTY, false, Enrichment.FRESH),
                        new ImageRecovery(Caller.EMPTY, false, Enrichment.CHANGED),
                        new ImageRecovery(Caller.EMPTY, false, Enrichment.UNTRACKED),
                        new ImageRecovery(Caller.EXACT, false, Enrichment.FRESH))
                .flatMap(
                        scenario ->
                                Stream.of(
                                        Arguments.of(false, scenario),
                                        Arguments.of(true, scenario)));
    }

    @ParameterizedTest(name = "image RAG recovery: stream={0}, scenario={1}")
    @MethodSource("imageRecoveryScenarios")
    @SuppressWarnings("removal")
    void imageRagContextWaitsForPendingTool(
            boolean stream, ImageRecovery scenario, @TempDir Path dir) {
        boolean exactRetry = scenario.caller() != Caller.NEW;
        boolean resumeWithoutInput = scenario.caller() == Caller.EMPTY;
        boolean hasPendingTool = scenario.pendingTool();
        boolean untracked = scenario.enrichment() == Enrichment.UNTRACKED;
        boolean changed = scenario.enrichment() == Enrichment.CHANGED;
        boolean persisted = scenario.enrichment() != Enrichment.FRESH;
        boolean replaced = scenario.caller() == Caller.REPLACED;
        var original = input("request", "REQUEST");
        var gateReminder = input("gate-reminder", "Please revise the rejected draft.");
        var pending =
                Msg.builder()
                        .id("pending")
                        .name("probe")
                        .role(MsgRole.ASSISTANT)
                        .content(ToolUseBlock.builder().id("probe-call").name("probe").build())
                        .build();
        var store = new JsonFileAgentStateStore(dir);
        var image = new ImageBlock(new URLSource("https://example.invalid/fixture.png"));
        var document = new Document(new DocumentMetadata(image, "document", "chunk"));
        var retrievals = new AtomicInteger();
        Knowledge knowledge =
                new Knowledge() {
                    @Override
                    public Mono<Void> addDocuments(List<Document> documents) {
                        return Mono.empty();
                    }

                    @Override
                    public Mono<List<Document>> retrieve(String query, RetrieveConfig config) {
                        if (resumeWithoutInput && persisted) {
                            assertTrue(query.startsWith("<retrieved_knowledge>"));
                        } else {
                            assertEquals(exactRetry ? "REQUEST" : "NEW REQUEST", query);
                        }
                        retrievals.incrementAndGet();
                        return Mono.just(List.of(document));
                    }
                };
        var rag = new GenericRAGHook(knowledge);
        var oldImage =
                changed ? new ImageBlock(new URLSource("https://example.invalid/old.png")) : image;
        var savedKnowledge =
                Msg.builder()
                        .id("saved-rag")
                        .name("user")
                        .role(MsgRole.USER)
                        .content(
                                TextBlock.builder()
                                        .text(
                                                "<retrieved_knowledge>Use the following content"
                                                        + " from the knowledge base(s) if it is"
                                                        + " helpful:\n\n")
                                        .build(),
                                TextBlock.builder().text("- Score: 0.000, Content: ").build(),
                                oldImage,
                                TextBlock.builder().text("\n</retrieved_knowledge>").build())
                        .build();
        var history = new ArrayList<Msg>();
        history.add(original);
        if (persisted) history.add(savedKnowledge);
        if (hasPendingTool) history.add(pending);
        store.save(
                "owner",
                "image-session",
                "agent_state",
                AgentState.builder()
                        .userId("owner")
                        .sessionId("image-session")
                        .context(history)
                        .finalAnswerRetry(List.of(gateReminder))
                        .shutdownInterrupted(true)
                        .shutdownInputMessageIds(List.of(original.getId()))
                        .shutdownAppliedInputs(
                                persisted && !untracked
                                        ? List.of(
                                                new AgentState.AppliedInputRef(
                                                        0, original.getId(), null),
                                                new AgentState.AppliedInputRef(
                                                        1, savedKnowledge.getId(), null))
                                        : List.of(
                                                new AgentState.AppliedInputRef(
                                                        0, original.getId(), null)))
                        .build());
        var model = new MockModel("OK");
        var toolkit = new Toolkit();
        var probe = new ProbeTool();
        toolkit.registerTool(probe);
        var runtime = RuntimeContext.builder().userId("owner").sessionId("image-session").build();
        var freshText = TextBlock.builder().text("NEW REQUEST").build();
        var freshInput =
                Msg.builder()
                        .id("different-request")
                        .role(MsgRole.USER)
                        .content(hasPendingTool ? List.of(freshText, image) : List.of(freshText))
                        .build();
        List<Msg> retry =
                resumeWithoutInput ? List.of() : List.of(exactRetry ? original : freshInput);
        var builder =
                ReActAgent.builder()
                        .name("probe")
                        .stateStore(store)
                        .model(model)
                        .hook(rag)
                        .toolkit(toolkit);
        if (replaced) {
            builder.hook(
                    new Hook() {
                        @Override
                        public int priority() {
                            return 51;
                        }

                        @Override
                        public <T extends HookEvent> Mono<T> onEvent(T event) {
                            if (event instanceof PreCallEvent preCall) {
                                var inputs = preCall.getInputMessages();
                                assertSame(original, inputs.get(inputs.size() - 2));
                                inputs.remove(inputs.size() - 2);
                            }
                            return Mono.just(event);
                        }
                    });
        }
        try (var agent = builder.build()) {
            Mono<?> result =
                    stream
                            ? agent.streamEvents(retry, runtime).collectList()
                            : agent.call(retry, runtime);
            if (hasPendingTool && (!exactRetry || replaced)) {
                var failure =
                        assertThrows(
                                IllegalStateException.class,
                                () -> result.block(Duration.ofSeconds(6)));
                assertTrue(
                        failure.getMessage().contains("Pending tool calls exist without results"));
                assertEquals(0, probe.calls.get());
                return;
            }
            assertNotNull(result.block(Duration.ofSeconds(6)));
            assertEquals(hasPendingTool ? 1 : 0, probe.calls.get());
            assertEquals(1, retrievals.get());
            var seen = model.getLastMessages();
            var order =
                    seen.stream()
                            .filter(
                                    m ->
                                            m.hasContentBlocks(ToolResultBlock.class)
                                                    || m.hasContentBlocks(ImageBlock.class))
                            .map(
                                    m ->
                                            m.hasContentBlocks(ImageBlock.class)
                                                    ? "image"
                                                    : "tool result")
                            .toList();
            var expectedOrder = new ArrayList<String>();
            if (persisted) expectedOrder.add("image");
            if (hasPendingTool) expectedOrder.add("tool result");
            if (!persisted || changed || untracked || !exactRetry) expectedOrder.add("image");
            assertEquals(expectedOrder, order);
            assertEquals(
                    exactRetry,
                    seen.stream().anyMatch(m -> gateReminder.getId().equals(m.getId())));
            var reopened =
                    new JsonFileAgentStateStore(dir)
                            .get("owner", "image-session", "agent_state", AgentState.class)
                            .orElseThrow();
            assertEquals(
                    expectedOrder.stream().filter("image"::equals).count(),
                    reopened.getContext().stream()
                            .filter(m -> m.hasContentBlocks(ImageBlock.class))
                            .count());
        }
    }

    @ParameterizedTest
    @CsvSource({"false, false", "true, false", "false, true", "true, true"})
    void floatingMetadataSurvivesFileCheckpoint(
            boolean stream, boolean changed, @TempDir Path directory) {
        var store = new JsonFileAgentStateStore(directory);
        float value = 7.5f;
        var original = floatInput(value);
        store.save(
                "owner",
                "float-session",
                "agent_state",
                AgentState.builder()
                        .userId("owner")
                        .sessionId("float-session")
                        .context(List.of(original))
                        .shutdownInterrupted(true)
                        .shutdownInputMessageIds(List.of(original.getId()))
                        .shutdownAppliedInputs(
                                List.of(new AgentState.AppliedInputRef(0, original.getId(), null)))
                        .build());
        var checkpoint =
                store.get("owner", "float-session", "agent_state", AgentState.class)
                        .orElseThrow()
                        .getContext()
                        .get(0);
        assertEquals(7.5d, checkpoint.getMetadata().get("score"));
        assertFalse(
                original.equals(checkpoint), "ordinary message equality remains type-sensitive");
        var model = new MockModel("OK");
        var runtime = RuntimeContext.builder().userId("owner").sessionId("float-session").build();
        try (var agent =
                ReActAgent.builder().name("probe").model(model).stateStore(store).build()) {
            var retry = List.of(floatInput(changed ? 8.5f : value));
            assertNotNull(
                    stream
                            ? agent.streamEvents(retry, runtime)
                                    .collectList()
                                    .block(Duration.ofSeconds(6))
                            : agent.call(retry, runtime).block(Duration.ofSeconds(6)));
            var reopened =
                    new JsonFileAgentStateStore(directory)
                            .get("owner", "float-session", "agent_state", AgentState.class)
                            .orElseThrow();
            var expected = changed ? List.of(7.5d, 8.5d) : List.of(7.5d);
            assertEquals(expected, replayedScores(model.getLastMessages()));
            assertEquals(expected, replayedScores(reopened.getContext()));
        }
    }

    private static Msg floatInput(float score) {
        return Msg.builder()
                .id("scored-input")
                .role(MsgRole.USER)
                .content(TextBlock.builder().text("REQUEST").build())
                .metadata(Map.of("score", score))
                .build();
    }

    private static List<Double> replayedScores(List<Msg> messages) {
        return messages.stream()
                .filter(m -> "scored-input".equals(m.getId()))
                .map(m -> ((Number) m.getMetadata().get("score")).doubleValue())
                .toList();
    }

    public static class ProbeTool {
        private final AtomicInteger calls = new AtomicInteger();

        @Tool(name = "probe", description = "Count local probe calls.")
        public String run() {
            calls.incrementAndGet();
            return "done";
        }
    }

    record RetryProbeOutput(String result) {}

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " \t"})
    void restoredCheckpointWithoutReliableInputIdsKeepsNewInput(String savedId, @TempDir Path dir) {
        String user = "owner";
        String session = "recovery";
        String inputId = savedId == null ? "new-input" : savedId;
        Msg savedInput = input(savedId == null ? "old-input" : savedId, "FIRST");
        var store = new JsonFileAgentStateStore(dir);
        store.save(
                user,
                session,
                "agent_state",
                AgentState.builder()
                        .sessionId(session)
                        .addMessage(savedInput)
                        .shutdownInterrupted(true)
                        .shutdownInputMessageIds(savedId == null ? null : List.of(savedId))
                        .build());

        var model = new MockModel("OK");
        try (var agent =
                ReActAgent.builder()
                        .name("probe")
                        .stateStore(new JsonFileAgentStateStore(dir))
                        .model(model)
                        .build()) {
            var context = RuntimeContext.builder().userId(user).sessionId(session).build();
            assertNotNull(
                    agent.call(List.of(input(inputId, "SECOND")), context)
                            .block(Duration.ofSeconds(6)));
            assertEquals(
                    List.of("FIRST", "SECOND"),
                    model.getLastMessages().stream()
                            .filter(m -> m.getRole() == MsgRole.USER)
                            .map(Msg::getTextContent)
                            .toList());
            var restored = agent.getAgentState(user, session);
            assertFalse(restored.isShutdownInterrupted());
            assertNull(restored.getShutdownInputMessageIds());
        }
    }

    @Test
    void interruptedBeforeHookCompletesDoesNotDropNextInput() throws Exception {
        var mgr = GracefulShutdownManager.getInstance();
        mgr.resetForTesting();
        mgr.setConfig(
                new GracefulShutdownConfig(Duration.ofMillis(100), PartialReasoningPolicy.SAVE));
        var reached = new CompletableFuture<Void>();
        var persisted = new CompletableFuture<byte[]>();
        var mapper = new ObjectMapper().findAndRegisterModules();
        var runtime =
                RuntimeContext.builder().userId("local-owner").sessionId("hook-session").build();
        var original =
                ReActAgent.builder()
                        .name("probe")
                        .model(new MockModel("unused"))
                        .hook(
                                new Hook() {
                                    @Override
                                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                                        if (!(event instanceof PreCallEvent))
                                            return Mono.just(event);
                                        return Mono.defer(
                                                () -> {
                                                    reached.complete(null);
                                                    return Mono.never();
                                                });
                                    }
                                })
                        .build();
        mgr.bindStateSaver(
                original,
                state -> {
                    try {
                        persisted.complete(mapper.writeValueAsBytes(state));
                    } catch (Exception err) {
                        persisted.completeExceptionally(err);
                    }
                });
        var task =
                original.call(List.of(input("never-applied", "ORIGINAL")), runtime)
                        .subscribe(x -> {}, x -> {});
        try {
            reached.get(6, TimeUnit.SECONDS);
            assertTrue(mgr.performGracefulShutdown());
            var snapshot = mapper.readValue(persisted.get(6, TimeUnit.SECONDS), AgentState.class);
            assertTrue(snapshot.isShutdownInterrupted());
            assertTrue(snapshot.getContext().stream().noneMatch(m -> m.getRole() == MsgRole.USER));
            task.dispose();
            mgr.resetForTesting();
            var store = new InMemoryAgentStateStore();
            store.save("local-owner", "hook-session", "agent_state", snapshot);
            var next = new MockModel("OK");
            try (var replacement =
                    ReActAgent.builder().name("probe").stateStore(store).model(next).build()) {
                var restored =
                        RuntimeContext.builder()
                                .userId("local-owner")
                                .sessionId("hook-session")
                                .build();
                assertNotNull(
                        replacement
                                .call(List.of(input("new", "NEW")), restored)
                                .block(Duration.ofSeconds(6)));
                assertEquals(
                        List.of("NEW"),
                        next.getLastMessages().stream()
                                .filter(m -> m.getRole() == MsgRole.USER)
                                .map(Msg::getTextContent)
                                .toList());
            }
        } finally {
            task.dispose();
            original.close();
            mgr.resetForTesting();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void timedShutdownRecordsIdentityThroughNativeJournalWithoutStandaloneSaver(boolean same)
            throws Exception {
        var mgr = GracefulShutdownManager.getInstance();
        mgr.resetForTesting();
        mgr.setConfig(
                new GracefulShutdownConfig(Duration.ofMillis(100), PartialReasoningPolicy.SAVE));
        var reached = new CompletableFuture<Void>();
        var sourceModel =
                new MockModel("unused") {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> msgs, List<ToolSchema> tools, GenerateOptions opts) {
                        return Flux.defer(
                                () -> {
                                    reached.complete(null);
                                    return Flux.never();
                                });
                    }
                };
        var store = new InMemoryThreadJournalStore();
        var runtime = RuntimeContext.builder().userId("owner").sessionId("native-session").build();
        var scopedState = new CompletableFuture<AgentState>();
        var capture =
                new Hook() {
                    @Override
                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                        if (event instanceof PreCallEvent pre)
                            scopedState.complete(pre.getRuntimeContext().getAgentState());
                        return Mono.just(event);
                    }
                };
        try (var original =
                ReActAgent.builder()
                        .name("journal-probe")
                        .model(sourceModel)
                        .threadJournalStore(store)
                        .hook(capture)
                        .build()) {
            var task =
                    original.call(List.of(input("native-original", "ORIGINAL")), runtime)
                            .subscribe(x -> {}, x -> {});
            try {
                reached.get(6, TimeUnit.SECONDS);
                assertTrue(mgr.performGracefulShutdown());
                var boundState = scopedState.get(6, TimeUnit.SECONDS);
                assertNotNull(boundState);
                await(() -> boundState.isShutdownInterrupted());
                task.dispose();
                var nextRuntime =
                        RuntimeContext.builder()
                                .userId("owner")
                                .sessionId("native-session")
                                .build();
                var next = new MockModel("OK");
                try (var replacement =
                        ReActAgent.builder()
                                .name("journal-probe")
                                .model(next)
                                .threadJournalStore(store)
                                .build()) {
                    var journal = replacement.threadJournal(nextRuntime);
                    await(
                            () ->
                                    journal.readAfter(0, 1000).stream()
                                            .anyMatch(e -> e.type().equals("run/end")));
                    var checkpoint = ThreadCheckpoints.exportState(journal);
                    assertTrue(checkpoint.isShutdownInterrupted());
                    assertEquals(
                            List.of("native-original"), checkpoint.getShutdownInputMessageIds());
                    assertEquals(
                            List.of("ORIGINAL"),
                            checkpoint.getContext().stream()
                                    .filter(m -> m.getRole() == MsgRole.USER)
                                    .map(Msg::getTextContent)
                                    .toList());
                    await(() -> mgr.getActiveRequestCount() == 0);
                    mgr.resetForTesting();
                    var msg =
                            same
                                    ? input("native-original", "ORIGINAL")
                                    : input("native-other", "NEW");
                    assertNotNull(
                            replacement
                                    .call(List.of(msg), nextRuntime)
                                    .block(Duration.ofSeconds(6)));
                    var seen =
                            next.getLastMessages().stream()
                                    .filter(m -> m.getRole() == MsgRole.USER)
                                    .map(Msg::getTextContent)
                                    .toList();
                    System.out.printf(
                            "native journal recovery same=%s, model input=%s%n", same, seen);
                    assertEquals(same ? List.of("ORIGINAL") : List.of("ORIGINAL", "NEW"), seen);
                }
            } finally {
                task.dispose();
            }
        } finally {
            mgr.resetForTesting();
        }
    }

    private static void await(java.util.function.BooleanSupplier ready)
            throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        while (!ready.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(ready.getAsBoolean(), "expected checkpoint condition did not occur");
    }

    private static Msg input(String id, String text) {
        return input(id, text, "none");
    }

    private static Msg input(String id, String text, String mode) {
        return Msg.builder()
                .metadata(
                        switch (mode) {
                            case "binary" -> Map.of("binary", new byte[] {1, 2, 3});
                            case "integer" -> Map.of("nested", List.of(Map.of("value", 7L)));
                            default -> null;
                        })
                .id(id)
                .role(MsgRole.USER)
                .content(TextBlock.builder().text(text).build())
                .build();
    }
}
